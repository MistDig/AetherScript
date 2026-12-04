package dev.aetherscript.core;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class NativeEventTest {
    private CompiledFeature compile(String declarations) {
        return new FeatureParser().parse(("feature protect version \"1\"\n" + declarations).getBytes(StandardCharsets.UTF_8), "aether");
    }
    private CompiledFeature.EventData data(String kind, String world) {
        var fields = new LinkedHashMap<String, ScriptValue>();
        CompiledFeature.eventFields(kind).forEach((name, type) -> fields.put(name,
            new ScriptValue(type, type == ScriptType.INTEGER ? 7L : name.equals("world") ? world : name.equals("block_type") ? "STONE" : "Alex")));
        return new CompiledFeature.EventData(kind, fields);
    }
    @Test void typedPayloadConditionalCancellationIsFreshAndBuffered() {
        var feature = compile("""
            on block_break permission "*" bypass "protect.builder" {
                let target = world == "world" && block_type == "STONE" && x == 7
                if target {
                    send "Protected " + player_name + " at " + text(x)
                    cancel
                }
            }
            """);
        var handler = feature.program().eventHandlers().getFirst();
        assertTrue(feature.program().eventOnly());
        assertEquals("protect.builder", handler.bypassPermission());
        var result = handler.evaluate(data("block_break", "world"));
        assertTrue(result.cancelled()); assertEquals("Protected Alex at 7", result.messages().getFirst().text());
        assertFalse(handler.evaluate(data("block_break", "other")).cancelled());
        assertTrue(handler.evaluate(data("block_break", "other")).messages().isEmpty());
        assertTrue(feature.definition().requires().containsAll(Set.of("runtime.event.block_break", "runtime.event.cancel")));
        assertThrows(IllegalArgumentException.class, () -> handler.evaluate(data("block_place", "world")));
        assertThrows(IllegalArgumentException.class, () -> new CompiledFeature.EventData("join", Map.of()));
    }
    @ParameterizedTest @ValueSource(strings={"join", "quit", "block_break", "block_place"})
    void allKindsExposeTypedSnapshots(String kind) {
        var feature = compile("on " + kind + " permission \"events.use\" {\nsend player_name + \" in \" + world\n}");
        assertEquals("Alex in world", feature.program().eventHandlers().getFirst().evaluate(data(kind, "world")).messages().getFirst().text());
        assertTrue(feature.definition().requires().contains("runtime.event." + kind));
    }
    @Test void blockDropsCarryAnOwnedCustomItemAndItsModelChangesTheSemanticHash() {
        String script = """
            on block_drop permission "*" {
                replace_drop(custom_item("shard", "amethyst_shard", "Raw Crystal", 1, "demo:shard"))
            }
            """;
        var feature = compile(script);
        var drop = feature.program().eventHandlers().getFirst().evaluate(data("block_drop", "world")).replacementDrop();
        assertEquals(new ScriptValue.ItemDescriptor("amethyst_shard", 1, "protect", "shard", "Raw Crystal", "demo:shard"), drop);
        assertTrue(feature.definition().requires().contains("runtime.event.replace_drop"));
        assertNotEquals(feature.irHash(), compile(script.replace("demo:shard", "demo:other")).irHash());
        assertThrows(ValidationException.class, () -> compile(script.replace("block_drop", "block_break")));
    }

    @Test void damageOverrideIsTypedAndBounded() {
        String script = """
            on entity_damage permission "*" {
                if world == "world" {
                    set_damage_milli(damage_milli + 500)
                }
            }
            """;
        var feature = compile(script);
        var handler = feature.program().eventHandlers().getFirst();
        assertEquals(507, handler.evaluate(data("entity_damage", "world")).baseDamageMilli());
        assertEquals(-1, handler.evaluate(data("entity_damage", "other")).baseDamageMilli());
        assertTrue(feature.definition().requires().contains("runtime.event.set_damage_milli"));
        assertThrows(ValidationException.class, () -> compile(script.replace("entity_damage", "entity_death")));
        assertThrows(ValidationException.class, () -> compile(script.replace("damage_milli + 500", "\"half\"")));
        for (String invalid : List.of("-1", "1000001", "500)\nset_damage_milli(600")) {
            var invalidHandler = compile(script.replace("damage_milli + 500", invalid)).program().eventHandlers().getFirst();
            assertThrows(ValidationException.class, () -> invalidHandler.evaluate(data("entity_damage", "world")));
        }
    }

    @Test void interactionCanQueueOnlyTheContainingCommandWithoutRequiredArguments() {
        String handler = "on block_interact permission \"*\" { run_self() }\n";
        assertThrows(ValidationException.class, () -> compile(handler));
        assertThrows(ValidationException.class, () -> compile("""
            command greet permission "greet.use" sender player {
                arg name: text
                send name
            }
            """ + handler));
        var feature = compile("command greet permission \"greet.use\" sender player { send \"Hi\" }\n" + handler);
        assertTrue(feature.program().eventHandlers().getFirst().evaluate(data("block_interact", "world")).runOwnCommand());
        assertTrue(feature.definition().requires().contains("runtime.event.run_self"));
    }

    @Test void mixedFeatureStreamsItsPreparedCommandMessagesThroughTheLiveHost() throws Exception {
        var feature = compile("""
            command greet permission "greet.use" sender player { send "Hi" }
            on item_interact permission "*" { run_self() }
            """);
        List<String> messages = new ArrayList<>();
        var context = new InvocationContext("protect", "test", UUID.randomUUID(), Set.copyOf(feature.definition().requires()),
            new ExecutionBudget(), () -> true, (descriptor, args, invocation) -> fail("No host callable expected"), messages::add);
        try (var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var returned = worker.submit(() -> feature.program().evaluate(List.of(), context)).get();
            assertEquals(List.of(new Feature.MessageAction("Hi")), returned);
        }
        assertEquals(List.of("Hi"), messages);
    }
    @ParameterizedTest @ValueSource(strings={
        "on damage permission \"*\" {\nsend \"x\"\n}",
        "on join permission \"*\" {\ncancel\n}",
        "on quit permission \"*\" {\nsend block_type\n}",
        "on block_break permission \"*\" {\nif x == \"7\" { cancel }\n}",
        "on join permission \"*\" {\narg x: text\n}",
        "on join permission \"*\" {\nrepeat 10 { send \"x\" }\n}",
        "on join permission \"*\" {\nlet a = [1,2]\n}",
        "on join permission \"*\" {\nlet a = map<text,text>()\n}",
        "on join permission \"*\" {\nsend player_name(1)\n}",
        "on join permission \"*\" bypass \"*\" {\nsend \"x\"\n}"
    })
    void rejectsUnsafeOrIllTypedProgramsAtSource(String declarations) {
        var error = assertThrows(ValidationException.class, () -> compile(declarations));
        assertTrue(error.line() > 0); assertTrue(error.column() > 0);
    }
    @Test void mixedCommandsAndEventsPreserveCommandAndSemanticIdentity() {
        String command = "command greet permission \"greet.use\" sender any {\nsend \"Hello\"\n}\n";
        var legacy = compile(command);
        var mixed = compile(command + "on join permission \"*\" {\nsend player_name\n}");
        assertFalse(mixed.program().eventOnly());
        assertThrows(ValidationException.class, () -> mixed.program().evaluate(List.of("unexpected")));
        assertEquals(legacy.definition().command().actions(), mixed.program().evaluate(List.of()));
        assertNotEquals(legacy.irHash(), mixed.irHash());
        assertEquals(mixed.irHash(), compile(command + "on join permission \"*\" {\nsend player_name\n}").irHash());
        assertNotEquals(mixed.irHash(), compile(command + "on quit permission \"*\" {\nsend player_name\n}").irHash());
        assertNotEquals(mixed.irHash(), compile(command + "on join permission \"*\" bypass \"build.use\" {\nsend player_name\n}").irHash());
    }
    @Test void eventOnlyFeaturesDoNotClaimCommands() {
        var eventOnly = compile("on join permission \"*\" {\nsend player_name\n}");
        var command = new FeatureParser().parse("feature other version \"1\"\ncommand protect permission \"other.use\" sender any {\nsend \"x\"\n}".getBytes(StandardCharsets.UTF_8), "aether");
        var registry = new Registry(); registry.replace(0, Map.of("protect", eventOnly, "other", command));
        assertFalse(registry.run("protect", true, permission -> true, message -> fail("Unexpected message")));
        assertTrue(registry.run("other", true, permission -> true, message -> {}));
    }
    @Test void restartRecoversEventOnlyAlongsideSameNamedCommand(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var scripts = temp.resolve("scripts"); java.nio.file.Files.createDirectories(scripts);
        java.nio.file.Files.writeString(scripts.resolve("protect.aether"), "feature protect version \"1\"\non block_place permission \"*\" {\ncancel\n}\n");
        java.nio.file.Files.writeString(scripts.resolve("other.aether"), "feature other version \"1\"\ncommand protect permission \"other.use\" sender any {\nsend \"x\"\n}\n");
        var store = new RevisionStore(temp.resolve("storage"), 5);
        var manager = new FeatureManager(new ScriptStore(scripts), store);
        var initial = manager.startup(); assertEquals(2, initial.target().size()); store.commit(initial.durable());
        java.nio.file.Files.writeString(scripts.resolve("protect.aether"), "broken");
        var reopened = new FeatureManager(new ScriptStore(scripts), new RevisionStore(temp.resolve("storage"), 5)).startup();
        assertEquals(2, reopened.target().size());
        assertTrue(reopened.target().get("protect").program().eventOnly());
        assertTrue(reopened.target().get("protect").program().eventHandlers().getFirst().evaluate(data("block_place", "world")).cancelled());
    }

    @Test void rejectsUnboundedHandlersAndMessageFanout() {
        assertThrows(ValidationException.class, () -> compile("on join permission \"*\" {\n" + "send \"x\"\n".repeat(33) + "}"));
        assertThrows(ValidationException.class, () -> compile("on join permission \"*\" {\nsend \"x\"\n}\n".repeat(17)));
    }

    @Test void eventAuthorityRequiresExplicitOwnerApproval(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var feature = compile("on block_break permission \"*\" {\ncancel\n}");
        var known = new HashSet<>(CompiledFeature.EVENT_CAPABILITIES); known.add(ScriptCapabilityPolicy.MESSAGE);
        var policy = new ScriptCapabilityPolicy(temp.resolve("policy.json"), known);
        assertThrows(ValidationException.class, () -> policy.validate(feature));
        policy.grant("protect", Set.of(ScriptCapabilityPolicy.MESSAGE, "runtime.event.block_break"));
        assertThrows(ValidationException.class, () -> policy.validate(feature));
        policy.grant("protect", Set.copyOf(feature.definition().requires()));
        assertDoesNotThrow(() -> policy.validate(feature));
        assertThrows(ValidationException.class, () -> policy.validateConnection(feature, Set.of(ScriptCapabilityPolicy.MESSAGE)));
    }

}
