"""Verify movement and durable timer claims through real player packets."""
import json
import shutil
import time


def verify_timers(command, check, connect, teleport, start, stop, passed, repo, scripts):
    for feature, capability in [('region-boundary', 'runtime.event.player_block_move'),
                                ('persistent-batch', 'scheduler.persistent')]:
        shutil.copyfile(repo / 'examples' / f'{feature}.aether', scripts / f'{feature}.aether')
        check(f'{feature}-permit', f'ais permit {feature} {capability}', 'CAPABILITIES_SAVED')
        check(f'{feature}-reload', f'ais reload {feature}', 'ACTIVE generation=')

    actor = connect('AetherHomeA')
    command('op AetherHomeA', 'operator')
    command('fill 14 79 7 18 79 9 minecraft:stone', 'Successfully filled')
    teleport(actor, 17, 8)
    first_event = len(actor.events)
    actor.request(op='move', x=15.75, y=80, z=8)
    actor.message('Entered the gathering zone.')
    command('tp AetherHomeA 15.5 80 8 90 0', 'Teleported')
    command('tp AetherHomeA 17 80 8', 'Teleported')
    actor.message('Left the gathering zone.')
    for text in ('Entered the gathering zone.', 'Left the gathering zone.'):
        assert sum(text in json.dumps(event) for event in actor.events[first_event:] if event['event'] == 'message') == 1
    passed('region-crossing', 'Movement entered once and a teleport exited once. Movement within the same block did not fire another boundary action.')

    other = connect('AetherHomeB')
    command('op AetherHomeB', 'operator')
    started = time.monotonic()
    actor.command('batchtimer start 20')
    actor.message('Batch started.')
    actor.command('batchtimer start 20')
    actor.message('A batch already exists.')
    actor.command('batchtimer claim')
    actor.message('No due batch.')
    other.command('batchtimer')
    other.message('No batch.')
    passed('timer-isolation', 'A pending deadline rejected restart and early claim, and another player could not see it.')
    actor.close()
    other.close()
    stop()
    assert time.monotonic() < started + 20, 'Paper did not stop before the timer expired'
    time.sleep(max(0, started + 22 - time.monotonic()))
    start()
    actor = connect('AetherHomeA')
    actor.command('batchtimer')
    actor.message('Batch is ready.')
    actor.command('batchtimer claim')
    actor.message('Batch finished.')
    actor.command('batchtimer claim')
    actor.message('No due batch.')
    passed('timer-offline-expiry-and-claim', 'The deadline became due while Paper was stopped and could be claimed exactly once after restart.')
