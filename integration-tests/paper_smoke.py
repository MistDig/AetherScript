"""Exercise a new loopback-only Paper server across saves, restarts and corruption."""
import argparse, hashlib, json, os, queue, re, shutil, subprocess, threading, time
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--server-jar', type=Path, required=True)
parser.add_argument('--work-dir', type=Path, required=True)
parser.add_argument('--java', default='java')
parser.add_argument('--startup-timeout', type=int, default=180, help='Startup deadline in seconds, including first-run downloads')
parser.add_argument('--accept-eula', action='store_true')
parser.add_argument('--existing-json', action='store_true', help='Seed a JSON example as an upgrade with no revision storage')
parser.add_argument('--aether', action='store_true', help='Exercise textual source, diagnostics and restart recovery')
parser.add_argument('--runtime-control', action='store_true', help='Exercise native functions/loops and owned real commands on Paper (requires --aether)')
parser.add_argument('--native-mcp', action='store_true', help='Exercise browser-approved real-player native MCP on fresh Paper (requires --aether and --client-dir)')
parser.add_argument('--homes', action='store_true', help='Exercise player homes with two translated protocol clients (requires --aether and --client-dir)')
parser.add_argument('--events', action='store_true', help='Exercise actual break and place packets with the homes protocol fixture (requires --homes)')
parser.add_argument('--hooks', action='store_true', help='Exercise item, entity and player lifecycle packets (requires --homes)')
parser.add_argument('--timers', action='store_true', help='Exercise region boundaries and offline timer expiry (requires --homes)')
parser.add_argument('--kits', action='store_true', help='Exercise inventory delivery and cooldown restart (requires --homes)')
parser.add_argument('--packages', action='store_true', help='Exercise a multi-file quest package and revision recovery (requires --homes)')
parser.add_argument('--economy', action='store_true', help='Exercise a contested purchase and scoped transactions (requires --homes)')
parser.add_argument('--menus', action='store_true', help='Exercise real inventory menu packets (requires --homes)')
parser.add_argument('--arenas', action='store_true', help='Exercise owned entity, combat and arena behavior (requires --homes)')
parser.add_argument('--provider-dir', type=Path, help='Exercise installed Vault/EssentialsX/WorldGuard bridge JARs (requires --homes)')
parser.add_argument('--3d-engine-jar', dest='engine3d_jar', type=Path, help='Check a local 3D Engine build and OBJ import on Paper (requires --aether)')
parser.add_argument('--addon-jar', type=Path, help='Exercise an independent Java addon (requires --homes)')
parser.add_argument('--client-dir', type=Path, help='External pinned ViaProxy/client dependency directory for --homes')
parser.add_argument('--pairing', action='store_true', help='Pair the packaged MCP with this disposable server and check live status and revocation')
parser.add_argument('--relay-config', type=Path, help='Optional path to a private relay.json for a live remote script-management test')
parser.add_argument('--browser-008', action='store_true', help='Exercise 0.0.8 web OAuth and full versus selected grants')
parser.add_argument('--browser-only', action='store_true', help='Test a fresh install with the shared relay in a real browser (requires Playwright)')
args = parser.parse_args()
if not 30 <= args.startup_timeout <= 900:
    parser.error('--startup-timeout must be 30..900 seconds')
if args.engine3d_jar and (not args.aether or any((args.native_mcp,args.homes,args.pairing,args.relay_config,args.runtime_control,args.browser_008,args.browser_only))):
    parser.error('--3d-engine-jar requires --aether and runs alone')
if args.existing_json and args.aether:
    parser.error('Choose --existing-json or --aether')
if args.runtime_control and not args.aether:
    parser.error('--runtime-control requires --aether')
if args.native_mcp and (not args.aether or args.client_dir is None):
    parser.error('--native-mcp requires --aether and --client-dir')
if args.native_mcp and (args.homes or args.runtime_control or args.browser_only or args.browser_008 or args.pairing or args.relay_config):
    parser.error('--native-mcp is a separate test mode')
if args.homes and (not args.aether or args.client_dir is None):
    parser.error('--homes requires --aether and --client-dir')
if args.events and not args.homes:
    parser.error('--events requires --homes')
if args.hooks and (not args.homes or any((args.events,args.kits,args.packages,args.economy,args.menus,args.arenas,args.addon_jar,args.provider_dir))):
    parser.error('--hooks requires --homes and runs separately from other player fixtures')
if args.timers and (not args.homes or any((args.events,args.hooks,args.kits,args.packages,args.economy,args.menus,args.arenas,args.addon_jar,args.provider_dir))):
    parser.error('--timers requires --homes and runs separately from other player fixtures')
if args.kits and (not args.homes or args.events):
    parser.error('--kits requires --homes and runs separately from --events')
if args.packages and (not args.homes or args.events or args.kits):
    parser.error('--packages requires --homes and runs separately from --events and --kits')
if args.economy and (not args.homes or args.events or args.kits or args.packages):
    parser.error('--economy requires --homes and runs separately from the other player fixtures')
if args.menus and (not args.homes or args.events or args.kits or args.packages or args.economy):
    parser.error('--menus requires --homes and runs separately from the other player fixtures')
if args.arenas and (not args.homes or args.events or args.kits or args.packages or args.economy or args.menus):
    parser.error('--arenas requires --homes and runs separately from the other player fixtures')
if args.homes and (args.runtime_control or args.browser_only or args.browser_008 or args.pairing or args.relay_config):
    parser.error('--homes is a separate test mode')
if args.addon_jar and (not args.homes or any((args.events,args.kits,args.packages,args.economy,args.menus,args.arenas))):
    parser.error('--addon-jar requires --homes and runs alone')
if args.provider_dir and (not args.homes or any((args.events,args.kits,args.packages,args.economy,args.menus,args.arenas,args.addon_jar))):
    parser.error('--provider-dir requires --homes and runs alone')
if not args.accept_eula:
    parser.error('Review https://aka.ms/MinecraftEULA and pass --accept-eula')
repo = Path(__file__).resolve().parents[1]
server = args.work_dir.resolve()
if server.exists():
    parser.error('work-dir must be a NEW disposable directory')
jar = args.server_jar.resolve()
if hashlib.sha256(jar.read_bytes()).hexdigest() != '192d277ea1ce29b2df3933dd488521d4555cc82be864ea8df811fe536e8aed43':
    parser.error('Expected Paper 26.3 build 245 checksum')
version = re.search(r'^version=(.+)$', (repo/'gradle.properties').read_text(), re.M).group(1)
(server/'plugins').mkdir(parents=True)
shutil.copy2(jar, server/'paper.jar')
shutil.copy2(repo/'plugin-paper/build/libs'/f'plugin-paper-{version}.jar', server/'plugins/AetherScript.jar')
addon = server/'plugins/PersonalWeatherAddon.jar' if args.addon_jar else None
if addon:
    shutil.copy2(args.addon_jar.resolve(), addon)
if args.engine3d_jar:
    shutil.copy2(args.engine3d_jar.resolve(), server/'plugins/3DEngine.jar')
    engine = server/'plugins/3DEngine'
    models = engine/'models'
    models.mkdir(parents=True)
    (engine/'config.yml').write_text('pack:\n  host: none\n  send: false\ntelemetry: false\nupdate-check: false\n', encoding='utf-8')
    (models/'aether-prop.obj').write_text('o aetherprop\nv 0 0 0\nv 1 0 0\nv 0 1 0\nv 0 0 1\nf 1 2 3\nf 1 4 2\nf 2 4 3\nf 3 4 1\n', encoding='utf-8')
if args.provider_dir:
    for name in ('Vault.jar', 'EssentialsX-2.22.0.jar', 'worldedit.jar', 'worldguard.jar'):
        shutil.copy2(args.provider_dir.resolve()/name, server/'plugins'/name)
(server/'eula.txt').write_text('eula=true\n')
port = int(os.environ.get('AETHER_SMOKE_PORT','25591'))
if not 1024 <= port <= 65535:
    parser.error('AETHER_SMOKE_PORT must be 1024..65535')
(server/'server.properties').write_text(f'server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\nview-distance=2\nsimulation-distance=2\nmax-players=2\nlevel-type=minecraft:flat\ngenerate-structures=false\nspawn-protection=0\n')
if args.homes or args.native_mcp:
    with (server/'server.properties').open('a') as properties:
        properties.write('allow-flight=true\nwhite-list=true\nenforce-whitelist=true\n')  # Loopback protocol clients do not run vanilla client physics.
    import uuid
    names = ['AetherHomeA', 'AetherHomeB']
    (server/'whitelist.json').write_text(json.dumps([
        dict(name=name, uuid=str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:'+name).encode('utf-8')).digest(), version=3)))
        for name in names]), encoding='utf-8')
evidence = []
lines = []
p = None
q = queue.Queue()

def redact(text):
    text = re.sub(r'/connect#code=[^\s]+', '/connect#[redacted]', text)
    text = re.sub(r'aether://pair\?[^\s]+', '[private pairing string]', text)
    return re.sub(r'(Pairing code[^\n]+?: )[^\r\n]+', r'\1[redacted]', text)

def expect(text, timeout=60):
    deadline = time.monotonic()+timeout
    while time.monotonic() < deadline:
        try:
            line = q.get(timeout=0.5)
        except queue.Empty:
            if p.poll() is not None:
                raise AssertionError(f'Server exited {p.returncode}: '+redact(''.join(lines[-20:])))
            continue
        if text in line:
            return line.strip()
    raise AssertionError('Timeout waiting for '+text+'\n'+redact(''.join(lines[-20:])))

def command(text, match):
    # The response is posted at a main-thread boundary; give the I/O worker time to finish cleanup.
    time.sleep(0.15)
    while not q.empty():
        q.get_nowait()
    p.stdin.write(text+'\n')
    p.stdin.flush()
    return expect(match, 45 if args.native_mcp else 30)

def check(name, text, match):
    detail = command(text, match)
    evidence.append(dict(test=name, result='pass', detail=detail))
    print(name+': pass', flush=True)
    return detail

def start(blocked=False):
    global p, q
    q = queue.Queue()
    offset = len(lines)
    p = subprocess.Popen([args.java, '-Xms512M', '-Xmx1536M', '-jar', 'paper.jar', '--nogui'], cwd=server,
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace',
        creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
    stream, output_queue = p.stdout, q
    def read():
        for line in stream:
            lines.append(line)
            output_queue.put(line)
    threading.Thread(target=read, daemon=True).start()
    expect('Done (', args.startup_timeout)
    target = 'Startup blocked:' if blocked else 'Ready. Restored'
    if not any(target in line for line in lines[offset:]):
        expect(target, 60)

def stop():
    if p is not None and p.poll() is None:
        p.stdin.write('stop\n')
        p.stdin.flush()
        try:
            p.wait(timeout=45)
        except subprocess.TimeoutExpired:
            p.terminate()
            p.wait(timeout=15)

data = server/'plugins/AetherScript'
if args.relay_config:
    data.mkdir(parents=True, exist_ok=True)
    shutil.copy2(args.relay_config, data / 'relay.json')
source = data/('scripts/hello-ai.aether' if args.aether else 'scripts/hello-ai.yml')
original = (repo/('examples/hello-ai.aether' if args.aether else 'examples/hello-ai.yml')).read_text(encoding='utf-8')
if args.existing_json:
    source.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(repo/'examples/hello-ai.json', source.with_suffix('.json'))
elif args.aether:
    source.parent.mkdir(parents=True, exist_ok=True)
    source.write_text(original, encoding='utf-8')

invalid_source = original.replace('let count = 2 + 3', 'let count = missing') if args.aether else original.replace('target: sender', 'target: everyone')
def edit(message):
    changed = original.replace('send greeting + " from AetherScript!"', 'send '+json.dumps(message)) if args.aether else original.replace('Hello from AetherScript!', message)
    source.write_text(changed, encoding='utf-8')
def history():
    return json.loads((data/'storage/manifest.json').read_text())['state']['features']['hello-ai']
if args.engine3d_jar:
    from zipfile import ZipFile
    try:
        start()
        command('version 3DEngine', '3DEngine version')
        command('3d list', 'aether-prop')
        command('helloai', 'Hello from AetherScript!')
        with ZipFile(server/'plugins/3DEngine/pack.zip') as built:
            assert any(name.startswith('assets/3dengine/') for name in built.namelist()), 'Built pack has no 3D Engine assets'
        evidence.append(dict(test='3d-engine-model-and-coexistence',result='pass',
            detail='3D Engine listed the original OBJ and built assets, while an AetherScript command ran on the same Paper server. Client rendering untested.'))
    finally:
        stop()
    (server/'smoke-results.json').write_text(json.dumps(evidence,indent=2),encoding='utf-8')
    print('PASS: 3D Engine OBJ build and AetherScript coexistence')
    raise SystemExit(0)

if args.native_mcp:
    from native_mcp_workflow import verify
    try:
        verify(command, start, stop, server, repo, args.java, evidence, args.client_dir.resolve())
    except Exception as error:
        import traceback
        frames = traceback.extract_tb(error.__traceback__)
        location = '; '.join(Path(frame.filename).name+':'+str(frame.lineno) for frame in frames[-4:])
        evidence.append(dict(test='native-mcp-smoke', result='fail', detail='Native protocol fixture failed ('+type(error).__name__+') at '+location+'; private browser URLs and OAuth values omitted'))
    finally:
        stop()
        (server/'smoke-console.log').write_text(redact(''.join(lines)), encoding='utf-8')
        (server/'smoke-results.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    if any(item['result'] == 'fail' for item in evidence):
        print(evidence[-1]['detail'], flush=True)
        raise SystemExit(1)
    client = 'actual Codex CLI exercised' if any(row['test']=='native-mcp-actual-codex-paper' for row in evidence) else 'actual AI apps untested'
    print(f'PASS: {len(evidence)} native MCP checks; 26.1 clients translated to 26.3; {client}', flush=True)
    raise SystemExit(0)
if args.homes:
    from homes_workflow import verify
    try:
        verify(command, start, stop, server, repo, args.java, evidence, args.client_dir.resolve(),
               events=args.events, kits=args.kits, packages=args.packages, economy=args.economy, menus=args.menus, arenas=args.arenas, addon=addon, bridge=bool(args.provider_dir), hooks=args.hooks, timers=args.timers)
    except Exception as error:
        evidence.append(dict(test='homes-smoke', result='fail', detail=str(error)))
    finally:
        stop()
        (server/'smoke-console.log').write_text(redact(''.join(lines)), encoding='utf-8')
        (server/'smoke-results.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    if any(item['result'] == 'fail' for item in evidence):
        print(evidence[-1]['detail'], flush=True)
        raise SystemExit(1)
    fixture = 'region and timer' if args.timers else 'player hooks' if args.hooks else 'provider bridge' if args.provider_dir else 'addon' if addon else 'arena' if args.arenas else 'menu' if args.menus else 'economy' if args.economy else 'quest package' if args.packages else 'kit' if args.kits else 'gameplay event' if args.events else 'homes'
    print(f'PASS: {len(evidence)} {fixture} checks; translated protocol clients', flush=True)
    raise SystemExit(0)
if args.runtime_control:
    from runtime_workflow import verify
    try:
        verify(command, start, stop, source, original, evidence)
    except Exception as error:
        evidence.append(dict(test='runtime-smoke', result='fail', detail=str(error)))
    finally:
        stop()
        (server/'smoke-console.log').write_text(redact(''.join(lines)), encoding='utf-8')
        (server/'smoke-results.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    if any(item['result'] == 'fail' for item in evidence):
        print(evidence[-1]['detail'], flush=True)
        raise SystemExit(1)
    print(f'PASS: {len(evidence)} runtime/command checks on Paper; two boots', flush=True)
    raise SystemExit(0)
if args.browser_only or args.browser_008:
    if args.relay_config:
        parser.error('Browser onboarding must work without relay.json')
    if args.browser_008:
        from browser_pairing_008 import verify
    else:
        from browser_pairing import verify
    try:
        start()
        verify(command, start, stop)
    finally:
        stop()
    print('PASS: fresh Paper install, browser consent, live status, restart and revocation')
    raise SystemExit(0)
try:
    start()
    check('startup-autoload', 'ais status', 'generation=1; features=1')
    if args.pairing:
        from paired_status import PairedClient
        client = PairedClient(repo, version, args.java, server)
        endpoint_line = command('ais pair', 'pairing endpoint:')
        code_line = expect('Pairing code (')
        client.pair(endpoint_line, code_line)
        client.check_generation(1)
        evidence.append(dict(test='packaged-mcp-pair', result='pass', detail='Console pairing granted status-only access to generation 1'))
    check('message-A', 'ais run hello-ai', 'Hello from AetherScript!')
    check('validate', 'ais validate', 'VALIDATED 1')
    check('unchanged-reload', 'ais reload hello-ai', 'UNCHANGED: no new revision; generation=1')
    if args.existing_json:
        assert not source.exists(), 'Bundled YAML must not conflict with existing JSON'
        evidence.append(dict(test='existing-json-upgrade', result='pass', detail='JSON activated; no conflicting bundled YAML was created'))
        source.with_suffix('.json').unlink()  # This disposable fixture switches to YAML for the following edits.
    elif args.aether:
        assert not source.with_suffix('.yml').exists(), 'Bundled YAML must not conflict with existing textual source'
        evidence.append(dict(test='textual-startup', result='pass', detail='Textual variables, expressions and condition compiled and invoked through Paper'))
    edit('Live revision B')
    check('live-reload', 'ais reload hello-ai', 'ACTIVE generation=2')
    if args.pairing:
        client.check_generation(2)
        check('revoke-pairing', 'ais unpair', 'revoked')
        client.check_revoked()
        evidence.append(dict(test='live-status-and-revocation', result='pass', detail='Generation advanced to 2, then the paired client lost live access'))
    check('message-B', 'ais run hello-ai', 'Live revision B')
    source.write_text(invalid_source, encoding='utf-8')
    check('invalid-edit-rejected', 'ais reload hello-ai', 'active generation unchanged')
    check('invalid-file-status', 'ais status hello-ai', 'RUNNING SAVED VERSION - file has errors')
    check('actionable-diagnostic', 'ais status hello-ai', 'Fix that editable file' if args.aether else 'Fix: set target to sender')
    check('diff-running-vs-editable', 'ais diff hello-ai', 'let count = missing' if args.aether else 'target: everyone')
    check('last-working-message', 'ais run hello-ai', 'Live revision B')
    assert history()['active'] == 2 and len(history()['revisions']) == 2
    stop()
    start()
    check('restart-invalid-edit-recovers-B', 'ais run hello-ai', 'Live revision B')
    check('restart-active-revision', 'ais status hello-ai', 'Running: saved revision #2')
    # Each change is distinct, so this checks actual swaps and pruning rather than 100 no-ops.
    for number in range(3, 103):
        edit(f'Live revision {number}')
        command('ais reload hello-ai', f'ACTIVE generation={number-1}')
    check('100-changed-reloads', 'ais status', 'generation=101; features=1')
    check('retention-five', 'ais history hello-ai', '5/5 saved versions')
    assert [r['number'] for r in history()['revisions']] == [98, 99, 100, 101, 102]
    assert len(list((data/'storage/revisions/hello-ai').glob('*.source'))) == 5
    before = source.read_bytes()
    check('rollback', 'ais rollback hello-ai', 'ACTIVE generation=102')
    assert source.read_bytes() == before and history()['active'] == 101
    check('rollback-message', 'ais run hello-ai', 'Live revision 101')
    check('rollback-edit-status', 'ais status hello-ai', 'file has unapplied changes')
    stop()
    start()
    check('rollback-held-on-restart', 'ais run hello-ai', 'Live revision 101')
    check('rollback-held-explanation', 'ais status hello-ai', 'Rollback is held across restart')
    check('explicit-reload-releases-hold', 'ais reload hello-ai', 'ACTIVE generation=2')
    check('editable-message-restored', 'ais run hello-ai', 'Live revision 102')
    if args.relay_config:
        from cloud_workflow import test_remote_scripts
        test_remote_scripts(repo, version, args.java, server, command)
        evidence.append(dict(test='cloud-remote-script-workflow', result='pass',
            detail='Paired MCP created and edited scoped source, verified live output and rejected stale, invalid, out-of-scope and revoked requests'))
    stop()
    # Corrupt the active saved bytes AND leave an invalid editable source: an older valid revision must win.
    h = history()
    active = next(r for r in h['revisions'] if r['number'] == h['active'])
    (data/'storage/revisions/hello-ai'/f"{active['hash']}.source").write_text('damaged')
    source.write_text(invalid_source, encoding='utf-8')
    start()
    check('corrupt-active-falls-back', 'ais run hello-ai', 'Live revision 101')
    check('corrupt-active-new-pointer', 'ais status hello-ai', 'Running: saved revision #101')
    stop()
    (data/'storage/manifest.json').write_text('{"broken":true}')
    start(blocked=True)
    check('corrupt-manifest-blocks-startup', 'ais status', 'ready=false')
    check('corrupt-manifest-explanation', 'ais status', 'STORAGE_CORRUPT')
    check('corrupt-manifest-blocks-run', 'ais run hello-ai', 'Feature unavailable or permission denied')
except Exception as error:
    evidence.append(dict(test='smoke', result='fail', detail=str(error)))
    print(str(error), flush=True)
finally:
    stop()
    if args.relay_config:
        (data/'relay.json').unlink(missing_ok=True)
    console = redact(''.join(lines))
    (server/'smoke-console.log').write_text(console, encoding='utf-8')
    (server/'smoke-results.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
if any(e['result']=='fail' for e in evidence):
    raise SystemExit(1)
print(f'PASS: {len(evidence)} Paper checks; five server boots; 100 distinct reloads', flush=True)
