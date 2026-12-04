package dev.aetherscript.core;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Bounded typed frontend. Argument-free scripts retain their preparation-time representation. */
public final class TextFrontend {
    public static final int MAX_NODES = 2048;
    public static final int MAX_STATEMENTS = 256;
    public static final int MAX_DEPTH = 32;
    public static final int MAX_STEPS = 8192;
    public static final int MAX_CALL_DEPTH = 32;
    public static final int MAX_FUNCTIONS = 32;
    public static final int MAX_COLLECTION = 256;
    public static final int MAX_COLLECTION_DEPTH = 8;
    // Retain the original reserved identifiers. New statement words are contextual
    // so an existing `let repeat = 3` remains valid after an engine upgrade.
    private static final List<String> RESERVED = List.of("true", "false", "text", "let", "send", "if", "else", "arg");

    private final CallableRegistry callables;
    public TextFrontend() { this(StandardCallables.create()); }
    public TextFrontend(CallableRegistry callables) { this.callables = java.util.Objects.requireNonNull(callables).snapshot(); }

    public CompiledFeature parse(byte[] source) {
        if (source.length > FeatureParser.MAX_BYTES) throw new ValidationException("$", "Source exceeds 65536 bytes", 1, 1);
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(source)).toString();
        } catch (CharacterCodingException error) {
            throw new ValidationException("$", "Invalid UTF-8 encoding. Save the source as UTF-8.", 1, 1);
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        return new Parser(new Lexer(text).scan(), callables).compile(source);
    }

    private enum Kind { NAME, NUMBER, STRING, SYMBOL, NEWLINE, END }
    private record Token(Kind kind, String text, int line, int column) {
        ValidationException error(String reason) { return new ValidationException("$", reason, line, column); }
    }
    private record Binding(String name, ScriptType type, Token declaration, int slot, boolean mutable) {}
    private record Argument(Binding binding, ScriptValue defaultValue) {}
    private static final class Function {
        final Token name;
        final List<Binding> parameters;
        final ScriptType result;
        final Map<Integer, ScriptValue> defaults;
        List<Statement> body;
        Function(Token name, List<Binding> parameters, ScriptType result, Map<Integer, ScriptValue> defaults) {
            this.name = name; this.parameters = List.copyOf(parameters); this.result = result; this.defaults = Map.copyOf(defaults);
        }
    }

    private static final class Lexer {
        private final String input;
        private final List<Token> tokens = new ArrayList<>();
        private int index, line = 1, column = 1;
        Lexer(String input) { this.input = input; }
        List<Token> scan() {
            while (index < input.length()) {
                char c = input.charAt(index);
                int startLine = line, startColumn = column;
                if (c == ' ' || c == '\t' || c == '\r') { advance(); continue; }
                if (c == '\n') { advance(); add(Kind.NEWLINE, "\n", startLine, startColumn); continue; }
                if (c == '/' && peek(1) == '/') {
                    while (index < input.length() && input.charAt(index) != '\n') advance();
                    continue;
                }
                if (Character.isLetter(c) && c < 128 || c == '_') {
                    int start = index;
                    do { advance(); } while (index < input.length() && isNamePart(input.charAt(index)));
                    add(Kind.NAME, input.substring(start, index), startLine, startColumn);
                } else if (c >= '0' && c <= '9') {
                    int start = index;
                    do { advance(); } while (index < input.length() && Character.isDigit(input.charAt(index)));
                    add(Kind.NUMBER, input.substring(start, index), startLine, startColumn);
                } else if (c == '"') {
                    advance(); StringBuilder value = new StringBuilder(); boolean closed = false;
                    while (index < input.length()) {
                        char next = input.charAt(index); advance();
                        if (next == '"') { closed = true; break; }
                        if (next == '\n' || next == '\r') throw error(startLine, startColumn, "Text cannot cross a source line. Use a supported escape.");
                        if (next == '\\') {
                            if (index == input.length()) throw error(startLine, startColumn, "Unclosed text literal");
                            char escape = input.charAt(index); advance();
                            next = switch (escape) {
                                case '"' -> '"'; case '\\' -> '\\'; case 'n' -> '\n'; case 'r' -> '\r'; case 't' -> '\t';
                                default -> throw error(line, column - 1, "Unsupported text escape. Use escaped quotes, backslash, n, r or t; write Unicode characters directly.");
                            };
                        }
                        value.append(next);
                        if (value.length() > FeatureParser.MAX_TEXT) throw error(startLine, startColumn, "Text exceeds 2048 UTF-16 units");
                    }
                    if (!closed) throw error(startLine, startColumn, "Unclosed text literal. Add a closing double quote.");
                    add(Kind.STRING, value.toString(), startLine, startColumn);
                } else {
                    String operator = Character.toString(c);
                    if (index + 1 < input.length() && List.of("==", "!=", "<=", ">=", "&&", "||").contains(input.substring(index, index + 2))) {
                        operator = input.substring(index, index + 2); advance();
                    } else if ("{}[](),.:+-*/%<>=!".indexOf(c) < 0) {
                        throw error(startLine, startColumn, "Unexpected character. Use the documented operators and double-quoted text.");
                    }
                    advance(); add(Kind.SYMBOL, operator, startLine, startColumn);
                }
            }
            add(Kind.END, "", line, column);
            return List.copyOf(tokens);
        }
        private boolean isNamePart(char c) { return c < 128 && (Character.isLetterOrDigit(c) || c == '_'); }
        private char peek(int ahead) { return index + ahead < input.length() ? input.charAt(index + ahead) : '\0'; }
        private void advance() {
            char c = input.charAt(index++);
            if (c == '\n') { line++; column = 1; } else column++;
        }
        private void add(Kind kind, String text, int line, int column) {
            if (tokens.size() >= 8192) throw error(line, column, "Token limit exceeded (8192)");
            tokens.add(new Token(kind, text, line, column));
        }
        private ValidationException error(int line, int column, String reason) { return new ValidationException("$", reason, line, column); }
    }

    private interface Expression {
        ScriptType type();
        int depth();
        ScriptValue evaluate(Execution execution);
    }
    private record Literal(ScriptValue value) implements Expression {
        public ScriptType type() { return value.type(); }
        public int depth() { return 1; }
        public ScriptValue evaluate(Execution execution) { execution.step(); return value; }
    }
    private record Name(Binding binding, Token token) implements Expression {
        public ScriptType type() { return binding.type(); }
        public int depth() { return 1; }
        public ScriptValue evaluate(Execution execution) { execution.step(); return execution.values.get(binding); }
    }
    private record Unary(Token operator, Expression operand, ScriptType type) implements Expression {
        public int depth() { return operand.depth() + 1; }
        public ScriptValue evaluate(Execution execution) {
            execution.step(); ScriptValue value = operand.evaluate(execution);
            if (operator.text().equals("!")) return new ScriptValue(ScriptType.BOOLEAN, !value.bool());
            try { return new ScriptValue(ScriptType.INTEGER, Math.negateExact(value.integer())); }
            catch (ArithmeticException error) { throw operator.error("Integer overflow. Keep arithmetic within signed 64-bit bounds."); }
        }
    }
    private record Binary(Expression left, Token operator, Expression right, ScriptType type) implements Expression {
        public int depth() { return Math.max(left.depth(), right.depth()) + 1; }
        public ScriptValue evaluate(Execution execution) {
            execution.step(); ScriptValue a = left.evaluate(execution);
            if (operator.text().equals("&&") && !a.bool()) return new ScriptValue(ScriptType.BOOLEAN, false);
            if (operator.text().equals("||") && a.bool()) return new ScriptValue(ScriptType.BOOLEAN, true);
            ScriptValue b = right.evaluate(execution);
            try {
                return switch (operator.text()) {
                    case "+" -> type == ScriptType.TEXT ? textValue(a.text() + b.text(), operator) : new ScriptValue(type, Math.addExact(a.integer(), b.integer()));
                    case "-" -> new ScriptValue(type, Math.subtractExact(a.integer(), b.integer()));
                    case "*" -> new ScriptValue(type, Math.multiplyExact(a.integer(), b.integer()));
                    case "/" -> {
                        if (b.integer() == 0) throw operator.error("Division by zero. Use a nonzero divisor.");
                        if (a.integer() == Long.MIN_VALUE && b.integer() == -1) throw new ArithmeticException();
                        yield new ScriptValue(type, a.integer() / b.integer());
                    }
                    case "%" -> {
                        if (b.integer() == 0) throw operator.error("Remainder by zero. Use a nonzero divisor.");
                        yield new ScriptValue(type, a.integer() % b.integer());
                    }
                    case "<" -> new ScriptValue(type, a.integer() < b.integer());
                    case "<=" -> new ScriptValue(type, a.integer() <= b.integer());
                    case ">" -> new ScriptValue(type, a.integer() > b.integer());
                    case ">=" -> new ScriptValue(type, a.integer() >= b.integer());
                    case "==" -> new ScriptValue(type, valuesEqual(a, b, execution, operator));
                    case "!=" -> new ScriptValue(type, !valuesEqual(a, b, execution, operator));
                    case "&&" -> new ScriptValue(type, a.bool() && b.bool());
                    case "||" -> new ScriptValue(type, a.bool() || b.bool());
                    default -> throw new AssertionError(operator.text());
                };
            } catch (ArithmeticException error) { throw operator.error("Integer overflow. Keep arithmetic within signed 64-bit bounds."); }
        }
    }
    private static boolean valuesEqual(ScriptValue left, ScriptValue right, Execution execution, Token token) {
        execution.step(token);
        if (left == right) return true;
        if (left.type().isRecord()) {
            for (String field : left.type().fields().keySet()) if (!valuesEqual(left.record().get(field), right.record().get(field), execution, token)) return false;
            return true;
        }
        if (left.type().isList()) {
            List<ScriptValue> a = left.list(), b = right.list();
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) if (!valuesEqual(a.get(i), b.get(i), execution, token)) return false;
            return true;
        }
        if (left.type().isMap()) {
            if (left.map().size() != right.map().size()) return false;
            for (var entry : left.map().entrySet()) {
                execution.step(token);
                var other = right.map().get(entry.getKey());
                if (other == null || !valuesEqual(entry.getValue(), other, execution, token)) return false;
            }
            return true;
        }
        if (left.type().isSet()) {
            if (left.set().size() != right.set().size()) return false;
            for (var value : left.set()) { execution.step(token); if (!right.set().contains(value)) return false; }
            return true;
        }
        if (left.type().kind() == ScriptType.Kind.OPTIONAL) {
            var a = left.optional(); var b = right.optional();
            return a.isEmpty() ? b.isEmpty() : b.isPresent() && valuesEqual(a.get(), b.get(), execution, token);
        }
        return left.value().equals(right.value());
    }

    private record AsText(Expression operand, Token token) implements Expression {
        public ScriptType type() { return ScriptType.TEXT; }
        public int depth() { return operand.depth() + 1; }
        public ScriptValue evaluate(Execution execution) { execution.step(); return textValue(operand.evaluate(execution).value().toString(), token); }
    }
    private record ItemValue(Expression material, Expression amount, Token token) implements Expression {
        public ScriptType type() { return ScriptType.ITEM; }
        public int depth() { return 1 + Math.max(material.depth(), amount.depth()); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token);
            var key = material.evaluate(execution).text();
            long count = amount.evaluate(execution).integer();
            if (count < 1 || count > 2304) throw token.error("Item amount must be 1..2304");
            try { return new ScriptValue(ScriptType.ITEM, new ScriptValue.ItemDescriptor(key, (int) count)); }
            catch (IllegalArgumentException invalid) { throw token.error(invalid.getMessage()); }
        }
    }
    private record InsideRegion(Expression location, List<Expression> corners, Token token) implements Expression {
        public ScriptType type() { return ScriptType.BOOLEAN; }
        public int depth() { return 1 + Math.max(location.depth(), corners.stream().mapToInt(Expression::depth).max().orElse(0)); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token); var point = location.evaluate(execution).location();
            long[] bounds = new long[6];
            for (int i = 0; i < 6; i++) bounds[i] = corners.get(i).evaluate(execution).integer();
            double[] position = {Math.floor(point.x()), Math.floor(point.y()), Math.floor(point.z())};
            boolean inside = true;
            for (int i = 0; i < 3; i++) inside &= position[i] >= Math.min(bounds[i], bounds[i + 3]) && position[i] <= Math.max(bounds[i], bounds[i + 3]);
            return new ScriptValue(ScriptType.BOOLEAN, inside);
        }
    }
    private record CustomItemValue(String featureId, Expression id, Expression material, Expression name, Expression amount, Expression model, Token token) implements Expression {
        public ScriptType type() { return ScriptType.ITEM; }
        public int depth() { return 1 + Math.max(Math.max(id.depth(), material.depth()), Math.max(Math.max(name.depth(), amount.depth()), model == null ? 0 : model.depth())); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token);
            String localId = id.evaluate(execution).text(), key = material.evaluate(execution).text(), display = name.evaluate(execution).text();
            long count = amount.evaluate(execution).integer();
            if (count < 1 || count > 2304) throw token.error("Item amount must be 1..2304");
            try { return new ScriptValue(ScriptType.ITEM, new ScriptValue.ItemDescriptor(key, (int) count, featureId, localId, display, model == null ? null : model.evaluate(execution).text())); }
            catch (IllegalArgumentException invalid) { throw token.error(invalid.getMessage()); }
        }
    }
    private record RecordValue(ScriptType type, List<Expression> fields, Token token) implements Expression {
        public int depth() { return 1 + fields.stream().mapToInt(Expression::depth).max().orElse(0); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token); var values = new java.util.LinkedHashMap<String, ScriptValue>(); int i = 0;
            for (String name : type.fields().keySet()) values.put(name, fields.get(i++).evaluate(execution));
            return new ScriptValue(type, values);
        }
    }
    private record Field(Expression record, String name, ScriptType type, Token token) implements Expression {
        public int depth() { return 1 + record.depth(); }
        public ScriptValue evaluate(Execution execution) { execution.step(token); return record.evaluate(execution).record().get(name); }
    }
    private record ListValue(ScriptType type, List<Expression> elements) implements Expression {
        public int depth() { return 1 + elements.stream().mapToInt(Expression::depth).max().orElse(0); }
        public ScriptValue evaluate(Execution execution) {
            execution.step();
            return new ScriptValue(type, elements.stream().map(element -> element.evaluate(execution)).toList());
        }
    }
    private record MapSetValue(ScriptType type, List<Expression> elements, Token token) implements Expression {
        public int depth() { return 1 + elements.stream().mapToInt(Expression::depth).max().orElse(0); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token);
            if (type.isMap()) {
                var values = new java.util.LinkedHashMap<ScriptValue, ScriptValue>();
                for (int i = 0; i < elements.size(); i += 2) {
                    var key = elements.get(i).evaluate(execution); var value = elements.get(i + 1).evaluate(execution);
                    execution.step(token);
                    if (values.putIfAbsent(key, value) != null) throw token.error("Duplicate map key; use put to replace a value");
                }
                return new ScriptValue(type, values);
            }
            var values = new java.util.LinkedHashSet<ScriptValue>();
            for (var element : elements) { execution.step(token); values.add(element.evaluate(execution)); }
            return new ScriptValue(type, values);
        }
    }
    private record CollectionOperation(String name, ScriptType type, List<Expression> arguments, Token token) implements Expression {
        public int depth() { return 1 + arguments.stream().mapToInt(Expression::depth).max().orElse(0); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token);
            var args = arguments.stream().map(value -> value.evaluate(execution)).toList();
            var collection = args.get(0);
            if (name.equals("length")) return new ScriptValue(ScriptType.INTEGER, (long) (collection.type().isMap() ? collection.map().size() : collection.set().size()));
            if (collection.type().isMap()) {
                var values = collection.map();
                if (name.equals("get")) return new ScriptValue(type, java.util.Optional.ofNullable(values.get(args.get(1))));
                if (name.equals("contains_key")) return new ScriptValue(type, values.containsKey(args.get(1)));
                for (int i = 0; i < values.size(); i++) execution.step(token);
                if (name.equals("keys")) return new ScriptValue(type, List.copyOf(values.keySet()));
                if (name.equals("values")) return new ScriptValue(type, List.copyOf(values.values()));
                var copy = new java.util.LinkedHashMap<>(values);
                if (name.equals("put")) {
                    if (!copy.containsKey(args.get(1)) && copy.size() >= MAX_COLLECTION) throw token.error("Map exceeds 256 entries");
                    copy.put(args.get(1), args.get(2));
                } else copy.remove(args.get(1));
                return new ScriptValue(type, copy);
            }
            var values = collection.set();
            if (name.equals("contains")) return new ScriptValue(type, values.contains(args.get(1)));
            for (int i = 0; i < values.size(); i++) execution.step(token);
            var copy = new java.util.LinkedHashSet<>(values);
            if (name.equals("add")) {
                if (!copy.contains(args.get(1)) && copy.size() >= MAX_COLLECTION) throw token.error("Set exceeds 256 elements");
                copy.add(args.get(1));
            } else copy.remove(args.get(1));
            return new ScriptValue(type, copy);
        }
    }
    private record Index(Expression collection, Expression index, Token token) implements Expression {
        public ScriptType type() { return collection.type().element(); }
        public int depth() { return 1 + Math.max(collection.depth(), index.depth()); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token); List<ScriptValue> values = collection.evaluate(execution).list();
            long offset = index.evaluate(execution).integer();
            if (offset < 0 || offset >= values.size()) throw token.error("List index out of bounds");
            return values.get((int) offset);
        }
    }
    private record ListOperation(Expression collection, Expression value, Token token) implements Expression {
        public ScriptType type() { return value == null ? ScriptType.INTEGER : collection.type(); }
        public int depth() { return 1 + Math.max(collection.depth(), value == null ? 0 : value.depth()); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token); List<ScriptValue> values = collection.evaluate(execution).list();
            if (value == null) return new ScriptValue(ScriptType.INTEGER, (long) values.size());
            if (values.size() >= MAX_COLLECTION) throw token.error("List exceeds 256 elements");
            ScriptValue added = value.evaluate(execution);
            for (int i = 0; i < values.size(); i++) execution.step(token);
            List<ScriptValue> result = new ArrayList<>(values.size() + 1); result.addAll(values); result.add(added);
            return new ScriptValue(type(), List.copyOf(result));
        }
    }
    private record NativeCall(CallableRegistry registry, CallableRegistry.Descriptor descriptor, List<Expression> arguments, Token token) implements Expression {
        public ScriptType type() { return descriptor.result(); }
        public int depth() { return 1 + arguments.stream().mapToInt(Expression::depth).max().orElse(0); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token);
            if (execution.context == null) throw token.error("HOST_CONTEXT_REQUIRED: Native call requires an invocation context");
            return registry.invoke(descriptor.dslName(), arguments.stream().map(value -> value.evaluate(execution)).toList(), execution.context, location(token));
        }
    }
    private record OptionalOperation(Expression operand, boolean unwrap, Token token) implements Expression {
        public ScriptType type() { return unwrap ? operand.type().element() : ScriptType.BOOLEAN; }
        public int depth() { return operand.depth() + 1; }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token); var value = operand.evaluate(execution).optional();
            return unwrap ? value.orElseThrow(() -> token.error("OPTIONAL_EMPTY: Cannot unwrap an empty optional")) : new ScriptValue(ScriptType.BOOLEAN, value.isPresent());
        }
    }
    private static SourceLocation location(Token token) { return token == null ? SourceLocation.UNKNOWN : new SourceLocation("$", token.line(), token.column()); }
    private record UnitCall(Expression expression) implements Statement { public void prepare(Execution execution) { expression.evaluate(execution); } }
    private record Call(Function function, List<Expression> arguments, Token token) implements Expression {
        public ScriptType type() { return function.result; }
        public int depth() { return 1 + arguments.stream().mapToInt(Expression::depth).max().orElse(0); }
        public ScriptValue evaluate(Execution execution) {
            execution.step(token);
            List<ScriptValue> values = arguments.stream().map(argument -> argument.evaluate(execution)).toList();
            if (execution.callDepth >= MAX_CALL_DEPTH) throw token.error("Function call depth exceeds 32");
            Map<Binding, ScriptValue> caller = execution.values;
            execution.values = new HashMap<>(); execution.callDepth++;
            for (int i = 0; i < function.parameters.size(); i++) execution.values.put(function.parameters.get(i), i < values.size() ? values.get(i) : function.defaults.get(i));
            ExecutionBudget.Scope scope = execution.context == null ? null : execution.context.budget().enter(location(token));
            try {
                for (Statement statement : function.body) statement.prepare(execution);
                if (function.result == ScriptType.UNIT) return new ScriptValue(ScriptType.UNIT, ScriptValue.Unit.INSTANCE);
                throw token.error("Function did not return a value");
            } catch (Returned returned) {
                return returned.value;
            } catch (ValidationException error) {
                throw new ValidationException(error.path(), error.reason() + "\n  called " + function.name.text() + " at line " + token.line() + ", column " + token.column(), error.line(), error.column());
            } finally { if (scope != null) scope.close(); execution.values = caller; execution.callDepth--; }
        }
    }
    private static ScriptValue textValue(String text, Token token) {
        if (text.length() > FeatureParser.MAX_TEXT) throw token.error("Text exceeds 2048 UTF-16 units");
        return new ScriptValue(ScriptType.TEXT, text);
    }

    private interface Statement { void prepare(Execution execution); }
    private record Let(Binding binding, Expression initializer) implements Statement {
        public void prepare(Execution execution) { execution.step(); execution.values.put(binding, initializer.evaluate(execution)); }
    }
    private record Assign(Binding binding, Expression value, Token token) implements Statement {
        public void prepare(Execution execution) { execution.step(token); execution.values.put(binding, value.evaluate(execution)); }
    }
    private record Loop(Expression condition, List<Statement> body, boolean counted, Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(token);
            long remaining = counted ? condition.evaluate(execution).integer() : 0;
            if (counted && remaining < 0) throw token.error("repeat count must be nonnegative");
            while (counted ? remaining-- > 0 : condition.evaluate(execution).bool()) {
                execution.step(token);
                try { for (Statement statement : body) statement.prepare(execution); }
                catch (LoopJump jump) { if (!jump.continueLoop) break; }
            }
        }
    }
    private record ScheduledLoop(CallableRegistry registry, Expression interval, Expression count, List<Statement> body, Token token) implements Statement {
        public void prepare(Execution execution) {
            ScriptValue ticks = interval.evaluate(execution);
            long times = count.evaluate(execution).integer();
            if (ticks.integer() < 1 || ticks.integer() > 1200 || times < 0 || times > 64)
                throw token.error("TIMER_LIMIT: expected 1..1200 ticks and 0..64 repeats");
            for (long index = 0; index < times; index++) {
                execution.step(token);
                registry.invoke("repeat_wait", List.of(ticks), execution.context, location(token));
                try { for (Statement statement : body) statement.prepare(execution); }
                catch (LoopJump jump) { if (!jump.continueLoop) break; }
            }
        }
    }
    private record For(Binding binding, Expression collection, List<Statement> body, Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(token);
            ScriptValue snapshot = collection.evaluate(execution);
            for (ScriptValue value : snapshot.type().isSet() ? snapshot.set() : snapshot.list()) {
                execution.step(token); execution.values.put(binding, value);
                try { for (Statement statement : body) statement.prepare(execution); }
                catch (LoopJump jump) { if (!jump.continueLoop) break; }
            }
        }
    }
    private static final class LoopJump extends RuntimeException {
        final boolean continueLoop;
        LoopJump(boolean continueLoop) { super(null, null, false, false); this.continueLoop = continueLoop; }
    }
    private record Jump(boolean continueLoop, Token token) implements Statement {
        public void prepare(Execution execution) { execution.step(token); throw new LoopJump(continueLoop); }
    }
    private static final class Returned extends RuntimeException {
        final ScriptValue value;
        Returned(ScriptValue value) { super(null, null, false, false); this.value = value; }
    }
    private record Return(Expression value, Token token) implements Statement {
        public void prepare(Execution execution) { execution.step(token); throw new Returned(value.evaluate(execution)); }
    }
    private record Send(Expression expression, Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(); String text = expression.evaluate(execution).text();
            if (text.isEmpty() || text.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0xA7))
                throw token.error("send requires nonempty plain text without controls or legacy formatting");
            if (execution.messages.size() >= FeatureParser.MAX_ACTIONS) throw token.error("A feature may emit at most 32 messages");
            if (execution.context != null) execution.context.send(text, location(token));
            execution.messages.add(new Feature.MessageAction(text));
        }
    }
    private record BlockHearts(Expression count, Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(token);
            long hearts = count.evaluate(execution).integer();
            if (hearts < 1 || hearts > 100) throw token.error("block_hearts count must be between 1 and 100");
            if (execution.blockHearts != 0) throw token.error("block_hearts may execute only once per handler");
            execution.blockHearts = (int) hearts;
        }
    }
    private record Cancel(Token token) implements Statement {
        public void prepare(Execution execution) { execution.step(token); execution.eventCancelled = true; }
    }
    private record ReplaceDrop(Expression item, Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(token);
            if (execution.replacementDrop != null) throw token.error("replace_drop may execute only once per handler");
            execution.replacementDrop = item.evaluate(execution).item();
        }
    }
    private record SetDamage(Expression amount, Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(token);
            long value = amount.evaluate(execution).integer();
            if (value < 0 || value > 1_000_000) throw token.error("set_damage_milli expects 0..1000000");
            if (execution.baseDamageMilli >= 0) throw token.error("set_damage_milli may execute only once per handler");
            execution.baseDamageMilli = value;
        }
    }
    private record RunOwnCommand(Token token) implements Statement {
        public void prepare(Execution execution) {
            execution.step(token);
            execution.runOwnCommand = true;
        }
    }
    private record Condition(Expression condition, List<Statement> yes, List<Statement> no) implements Statement {
        public void prepare(Execution execution) {
            execution.step();
            for (Statement statement : condition.evaluate(execution).bool() ? yes : no) statement.prepare(execution);
        }
    }
    private static final class Execution {
        Map<Binding, ScriptValue> values = new HashMap<>();
        final List<Feature.MessageAction> messages = new ArrayList<>();
        final InvocationContext context;
        Execution() { this(null); }
        Execution(InvocationContext context) { this.context = context; }
        private int steps, callDepth;
        private boolean eventCancelled;
        private int blockHearts;
        private ScriptValue.ItemDescriptor replacementDrop;
        private boolean runOwnCommand;
        private long baseDamageMilli = -1;
        void step() {
            step(null);
        }
        void step(Token token) {
            if (context != null) { context.checkActive(location(token)); context.budget().step(location(token)); }
            if (++steps > MAX_STEPS) {
                if (token != null) throw token.error("Execution budget exceeded (8192 steps)");
                throw new ValidationException("$", "Execution budget exceeded (8192 steps)", 1, 1);
            }
        }
    }

    private record NativeEventHandler(String kind, String permission, String bypassPermission, Map<String, Binding> fields, List<Statement> body) implements CompiledFeature.EventHandler {
        public CompiledFeature.EventResult evaluate(CompiledFeature.EventData data) {
            if (!kind.equals(data.kind())) throw new IllegalArgumentException("Event kind does not match handler");
            Execution execution = new Execution();
            fields.forEach((name, binding) -> execution.values.put(binding, data.fields().get(name)));
            for (Statement statement : body) statement.prepare(execution);
            return new CompiledFeature.EventResult(execution.messages, execution.eventCancelled, execution.blockHearts,
                execution.replacementDrop, execution.runOwnCommand, execution.baseDamageMilli);
        }
    }
    private record EventProgram(CompiledFeature command, List<NativeEventHandler> handlers, String sourceHash) implements CompiledFeature.Program {
        public boolean eventOnly() { return command == null; }
        public List<CompiledFeature.EventHandler> eventHandlers() { return List.copyOf(handlers); }
        public List<Feature.MessageAction> evaluate(List<String> arguments) { return evaluate(arguments, null); }
        public List<Feature.MessageAction> evaluate(List<String> arguments, InvocationContext context) {
            if (command == null) throw new ValidationException("$", "Event-only features have no command");
            if (command.program() != null) return command.program().evaluate(arguments, context);
            if (!InvocationArguments.checked(arguments).isEmpty())
                throw new ValidationException("$.arguments", "This feature takes no invocation arguments");
            var actions = command.definition().command().actions();
            if (context != null) for (var action : actions) context.send(action.text(), location(null));
            return actions;
        }
        @Override public boolean equals(Object other) { return other instanceof EventProgram program && sourceHash.equals(program.sourceHash); }
        @Override public int hashCode() { return sourceHash.hashCode(); }
    }

    private record RuntimeProgram(List<Argument> arguments, List<Statement> body, String sourceHash, boolean hostRequired) implements CompiledFeature.Program {
        RuntimeProgram { arguments = List.copyOf(arguments); body = List.copyOf(body); }
        // Recursive call graphs contain function identity references. Equal source
        // compiled by this frontend is still the same immutable program, including
        // for unchanged reloads and saved-revision reconstruction.
        @Override public boolean equals(Object other) { return other instanceof RuntimeProgram program && sourceHash.equals(program.sourceHash); }
        @Override public int hashCode() { return sourceHash.hashCode(); }
        public List<Feature.MessageAction> evaluate(List<String> rawArguments) {
            return evaluate(rawArguments, null);
        }
        @Override public List<Feature.MessageAction> evaluate(List<String> rawArguments, InvocationContext context) {
            if (hostRequired && context == null) throw new ValidationException("$", "HOST_CONTEXT_REQUIRED: Native calls require an invocation context", 1, 1);
            List<String> supplied = InvocationArguments.checked(rawArguments);
            if (supplied.size() > arguments.size())
                throw new ValidationException("$.arguments", "Too many arguments. This command accepts at most " + arguments.size());
            Execution execution = new Execution(context);
            for (int index = 0; index < arguments.size(); index++) {
                Argument argument = arguments.get(index);
                ScriptValue value = argument.defaultValue();
                if (index < supplied.size()) value = parseArgument(argument, supplied.get(index), index);
                if (value == null) throw argumentError(argument, index, "Missing required argument '" + argument.binding().name() + "'");
                execution.values.put(argument.binding(), value);
            }
            for (Statement statement : body) statement.prepare(execution);
            return List.copyOf(execution.messages);
        }
        private ScriptValue parseArgument(Argument argument, String raw, int index) {
            ScriptType type = argument.binding().type();
            if (type == ScriptType.TEXT) return new ScriptValue(type, raw);
            if (type == ScriptType.BOOLEAN && (raw.equals("true") || raw.equals("false"))) return new ScriptValue(type, Boolean.parseBoolean(raw));
            if (type == ScriptType.INTEGER && raw.matches("[+-]?[0-9]+")) {
                try { return new ScriptValue(type, Long.parseLong(raw)); }
                catch (NumberFormatException ignored) { }
            }
            throw argumentError(argument, index, "Argument '" + argument.binding().name() + "' requires " + type.name().toLowerCase(java.util.Locale.ROOT));
        }
        private ValidationException argumentError(Argument argument, int index, String reason) {
            Token token = argument.binding().declaration();
            return new ValidationException("$.arguments[" + index + "]", reason, token.line(), token.column());
        }
    }
    private static int maximumMessages(List<Statement> body) {
        int total = 0;
        for (Statement statement : body) {
            if (statement instanceof Send) total++;
            else if (statement instanceof Condition condition) total += Math.max(maximumMessages(condition.yes()), maximumMessages(condition.no()));
        }
        return total;
    }
    private static boolean usesName(Expression value) {
        return switch (value) {
            case Name ignored -> true;
            case RecordValue record -> record.fields().stream().anyMatch(TextFrontend::usesName);
            case Field field -> usesName(field.record());
            case Unary unary -> usesName(unary.operand());
            case Binary binary -> usesName(binary.left()) || usesName(binary.right());
            case AsText conversion -> usesName(conversion.operand());
            case InsideRegion region -> usesName(region.location()) || region.corners().stream().anyMatch(TextFrontend::usesName);
            case CustomItemValue item -> usesName(item.id()) || usesName(item.material()) || usesName(item.name()) || usesName(item.amount());
            case ItemValue item -> usesName(item.material()) || usesName(item.amount());
            case ListValue list -> list.elements().stream().anyMatch(TextFrontend::usesName);
            case MapSetValue collection -> collection.elements().stream().anyMatch(TextFrontend::usesName);
            case CollectionOperation operation -> operation.arguments().stream().anyMatch(TextFrontend::usesName);
            case Index item -> usesName(item.collection()) || usesName(item.index());
            case ListOperation operation -> usesName(operation.collection()) || operation.value() != null && usesName(operation.value());
            case Call ignored -> true;
            case NativeCall ignored -> true;
            case OptionalOperation operation -> usesName(operation.operand());
            default -> false;
        };
    }
    private static Object constantDescription(ScriptValue value, Execution budget, Token token) {
        budget.step(token);
        Object content;
        if (value.type().isRecord()) content = value.type().fields().keySet().stream().map(field -> List.of(field, constantDescription(value.record().get(field), budget, token))).toList();
        else if (value.type().isList()) content = value.list().stream().map(element -> constantDescription(element, budget, token)).toList();
        else if (value.type().isMap()) content = value.map().entrySet().stream().map(entry -> List.of(constantDescription(entry.getKey(), budget, token), constantDescription(entry.getValue(), budget, token))).toList();
        else if (value.type().isSet()) content = value.set().stream().map(element -> constantDescription(element, budget, token)).toList();
        else if (value.type().kind() == ScriptType.Kind.OPTIONAL) content = value.optional().stream().map(element -> constantDescription(element, budget, token)).toList();
        else content = value.value();
        return List.of(value.type().name(), content);
    }
    private static Object functionDescription(Function function) {
        Object original = List.of(function.name.text(), function.result.name(),
            function.parameters.stream().map(parameter -> List.of(parameter.slot(), parameter.type().name())).toList(), statementsDescription(function.body));
        if (function.defaults.isEmpty()) return original;
        Execution budget = new Execution(); List<Object> defaults = new ArrayList<>();
        for (int i = 0; i < function.parameters.size(); i++) {
            ScriptValue value = function.defaults.get(i);
            defaults.add(value == null ? List.of() : constantDescription(value, budget, function.parameters.get(i).declaration()));
        }
        return List.of(original, "parameter-defaults-v1", defaults);
    }
    private static List<Object> statementsDescription(List<Statement> statements) {
        return statements.stream().map(statement -> switch (statement) {
            case BlockHearts hearts -> (Object) List.of("block_hearts", expressionDescription(hearts.count()));
            case ReplaceDrop drop -> (Object) List.of("replace_drop", expressionDescription(drop.item()));
            case SetDamage damage -> (Object) List.of("set_damage_milli", expressionDescription(damage.amount()));
            case RunOwnCommand run -> (Object) List.of("run_self");
            case Cancel cancel -> (Object) List.of("cancel");
            case UnitCall call -> (Object) List.of("unit-call", expressionDescription(call.expression()));
            case Let let -> (Object) List.of("let", let.binding().slot(), expressionDescription(let.initializer()));
            case Send send -> (Object) List.of("send", expressionDescription(send.expression()));
            case Condition condition -> (Object) List.of("if", expressionDescription(condition.condition()), statementsDescription(condition.yes()), statementsDescription(condition.no()));
            case Assign assign -> (Object) List.of("set", assign.binding().slot(), expressionDescription(assign.value()));
            case Loop loop -> (Object) List.of(loop.counted() ? "repeat" : "while", expressionDescription(loop.condition()), statementsDescription(loop.body()));
            case ScheduledLoop loop -> (Object) List.of("every", expressionDescription(loop.interval()), expressionDescription(loop.count()), statementsDescription(loop.body()));
            case For loop -> (Object) List.of("for", loop.binding().slot(), expressionDescription(loop.collection()), statementsDescription(loop.body()));
            case Jump jump -> (Object) List.of(jump.continueLoop() ? "continue" : "break");
            case Return returned -> (Object) List.of("return", expressionDescription(returned.value()));
            default -> throw new AssertionError("Unknown statement");
        }).toList();
    }
    private static Object expressionDescription(Expression expression) {
        return switch (expression) {
            case RecordValue record -> List.of("record", record.type(), record.fields().stream().map(TextFrontend::expressionDescription).toList());
            case Field field -> List.of("field", expressionDescription(field.record()), field.name());
            case Literal literal -> List.of("literal", literal.type().name(), literal.value().value());
            case Name name -> List.of("binding", name.binding().slot());
            case Unary unary -> List.of("unary", unary.operator().text(), expressionDescription(unary.operand()));
            case Binary binary -> List.of("binary", binary.operator().text(), expressionDescription(binary.left()), expressionDescription(binary.right()));
            case AsText conversion -> List.of("text", expressionDescription(conversion.operand()));
            case InsideRegion region -> List.of("inside-region-v1", expressionDescription(region.location()), region.corners().stream().map(TextFrontend::expressionDescription).toList());
            case CustomItemValue item -> {
                var descriptor = List.of("custom-item-v1", item.featureId(), expressionDescription(item.id()),
                    expressionDescription(item.material()), expressionDescription(item.name()), expressionDescription(item.amount()));
                yield item.model() == null ? descriptor : List.of(descriptor, expressionDescription(item.model()));
            }
            case ItemValue item -> List.of("item", expressionDescription(item.material()), expressionDescription(item.amount()));
            case ListValue list -> List.of("list", list.type().name(), list.elements().stream().map(TextFrontend::expressionDescription).toList());
            case MapSetValue collection -> List.of("collection", collection.type().name(), collection.elements().stream().map(TextFrontend::expressionDescription).toList());
            case CollectionOperation operation -> List.of("collection-operation", operation.name(), operation.type().name(), operation.arguments().stream().map(TextFrontend::expressionDescription).toList());
            case Index item -> List.of("index", expressionDescription(item.collection()), expressionDescription(item.index()));
            case ListOperation operation -> List.of(operation.value() == null ? "length" : "append", expressionDescription(operation.collection()), operation.value() == null ? List.of() : expressionDescription(operation.value()));
            case NativeCall call -> List.of("native-call", call.descriptor().id(), call.type().name(), call.arguments().stream().map(TextFrontend::expressionDescription).toList());
            case OptionalOperation operation -> List.of(operation.unwrap() ? "unwrap" : "is_some", expressionDescription(operation.operand()));
            case Call call -> List.of("call", call.function().name.text(), call.arguments().stream().map(TextFrontend::expressionDescription).toList());
            default -> throw new AssertionError("Unknown expression");
        };
    }

    private static final class Parser {
        private final List<Token> tokens;
        private final Deque<Map<String, Binding>> scopes = new ArrayDeque<>();
        private final List<Argument> arguments = new ArrayList<>();
        private final Map<String, ScriptType> records = new java.util.LinkedHashMap<>();
        private final Map<String, Function> functions = new java.util.LinkedHashMap<>();
        private Function currentFunction;
        private final CallableRegistry callables;
        private final java.util.Set<String> capabilities = new java.util.TreeSet<>(List.of("runtime.message.send"));
        private boolean advanced, hostRequired;
        private String currentFeatureId;
        private String eventKind;
        private boolean eventCommandAcceptsNoArguments;
        private int index, nodes, statements, blockDepth, expressionDepth, bindings, loopDepth;
        Parser(List<Token> tokens, CallableRegistry callables) { this.tokens = tokens; this.callables = callables; }
        CompiledFeature compile(byte[] original) {
            newlines(); expect("feature"); String id = logicalId(); currentFeatureId = id;
            expect("version"); Token versionToken = require(Kind.STRING, "Feature version must be double-quoted text");
            bounded(versionToken, 64, "Feature version"); lineEnd();
            while (matches("record") || matches("fn")) { if (matches("record")) recordDeclaration(); else function(); newlines(); }
            if (matches("on")) return events(null, id, versionToken.text(), original);
            expect("command"); Token commandToken = peek(); String name = logicalId();
            expect("permission"); Token permission = require(Kind.STRING, "Permission must be explicit double-quoted text");
            if (permission.text().length() > 128 || !permission.text().matches("[a-z][a-z0-9_-]*(\\.[a-z0-9_-]+)+"))
                throw permission.error("Permission must be an explicit dotted node without wildcards, at most 128 characters");
            expect("sender"); Token sender = require(Kind.NAME, "Expected sender any or player");
            if (!List.of("any", "player").contains(sender.text())) throw sender.error("Sender must be any or player");
            List<Statement> body = block(); newlines();
            if (peek().kind() != Kind.END && !matches("on")) throw peek().error("Expected end of file or an on event declaration; only one command is supported.");
            if (arguments.isEmpty() && !advanced) {
                Execution execution = new Execution();
                for (Statement statement : body) statement.prepare(execution);
                if (execution.messages.isEmpty()) throw commandToken.error("The selected branch must send at least one message");
                Feature feature = definition(id, versionToken.text(), name, permission.text(), sender.text(), execution.messages);
                return events(compiled(feature, original, null, feature), id, versionToken.text(), original);
            }
            int messages = maximumMessages(body);
            if (!advanced && (messages == 0 || messages > FeatureParser.MAX_ACTIONS))
                throw commandToken.error("Runtime commands must contain a send and emit at most 32 messages on any branch");
            Feature feature = definition(id, versionToken.text(), name, permission.text(), sender.text(), List.of());
            RuntimeProgram program = new RuntimeProgram(arguments, body, FeatureParser.hash(original), hostRequired);
            Object semantic = List.of(advanced ? "aether-runtime-control-v1" : "aether-runtime-arguments-v1", feature,
                arguments.stream().map(argument -> List.of(argument.binding().name(), argument.binding().type().name(),
                    argument.defaultValue() == null ? List.of() : List.of(argument.defaultValue().value()))).toList(),
                statementsDescription(body));
            if (advanced) semantic = List.of(semantic, functions.values().stream().map(TextFrontend::functionDescription).toList());
            if (!records.isEmpty()) semantic = List.of(semantic, "named-records-v1", List.copyOf(records.values()));
            return events(compiled(feature, original, program, semantic), id, versionToken.text(), original);
        }
        private CompiledFeature events(CompiledFeature command, String id, String version, byte[] original) {
            if (peek().kind() == Kind.END && command != null) return command;
            eventCommandAcceptsNoArguments = command != null && arguments.stream().allMatch(arg -> arg.defaultValue() != null);
            List<NativeEventHandler> handlers = new ArrayList<>();
            while (matches("on")) {
                Token start = take();
                if (handlers.size() >= 16) throw start.error("A feature supports at most 16 event handlers");
                Token kind = require(Kind.NAME, "Expected a supported player, block or entity event");
                Map<String, ScriptType> fields;
                try { fields = CompiledFeature.eventFields(kind.text()); }
                catch (IllegalArgumentException failure) { throw kind.error(failure.getMessage()); }
                expect("permission"); Token permission = require(Kind.STRING, "Event permission must be explicit double-quoted text");
                if (!permission.text().equals("*") && (permission.text().length() > 128 || !permission.text().matches("[a-z][a-z0-9_-]*(\\.[a-z0-9_-]+)+")))
                    throw permission.error("Permission must be an explicit dotted node without wildcards, at most 128 characters");
                String bypass = null;
                if (matches("bypass")) {
                    take(); Token node = require(Kind.STRING, "Bypass permission must be double-quoted text");
                    if (node.text().length() > 128 || !node.text().matches("[a-z][a-z0-9_-]*(\\.[a-z0-9_-]+)+")) throw node.error("Bypass permission must be an explicit dotted node without wildcards");
                    bypass = node.text();
                }
                capabilities.add("runtime.event." + kind.text());
                Map<String, Binding> eventBindings = new java.util.LinkedHashMap<>();
                fields.forEach((name, type) -> eventBindings.put(name, new Binding(name, type, kind, bindings++, false)));
                scopes.push(eventBindings); eventKind = kind.text();
                List<Statement> body = block();
                if (maximumMessages(body) > FeatureParser.MAX_ACTIONS) throw kind.error("Event handlers may emit at most 32 messages on any branch");
                eventKind = null; scopes.pop(); newlines();
                handlers.add(new NativeEventHandler(kind.text(), permission.text(), bypass, Map.copyOf(eventBindings), body));
            }
            if (peek().kind() != Kind.END) throw peek().error("Expected on event declaration or end of file");
            Feature definition = command == null ? definition(id, version, id, "aetherscript.events", "player", List.of()) : new Feature(1, id, version, List.copyOf(capabilities), command.definition().command());
            var program = new EventProgram(command, List.copyOf(handlers), FeatureParser.hash(original));
            return compiled(definition, original, program, List.of("aether-events-v1", command == null ? List.of() : command.irHash(),
                definition, handlers.stream().map(handler -> List.of(handler.kind(), handler.permission(), handler.bypassPermission() == null ? "" : handler.bypassPermission(), statementsDescription(handler.body()))).toList()));
        }
        private void recordDeclaration() {
            Token start = take(); advanced = true;
            if (records.size() >= 32) throw start.error("A feature supports at most 32 records");
            Token name = identifier("Expected a record name");
            if (records.containsKey(name.text()) || functions.containsKey(name.text()) || callables.descriptor(name.text()) != null || List.of("text", "integer", "boolean", "list", "map", "set", "optional", "uuid", "location", "item", "world", "block", "unit").contains(name.text())) throw name.error("Record name is already declared or reserved");
            expect("("); var fields = new java.util.LinkedHashMap<String, ScriptType>();
            if (!matches(")")) do {
                Token field = identifier("Expected a record field name");
                if (fields.size() >= 16) throw field.error("Records support at most 16 fields");
                expect(":"); ScriptType type = declaredType();
                if (fields.putIfAbsent(field.text(), type) != null) throw field.error("Duplicate record field");
                if (!matches(",")) break; take();
            } while (true);
            expect(")");
            try { records.put(name.text(), ScriptType.record(name.text(), fields)); } catch (IllegalArgumentException invalid) { throw name.error(invalid.getMessage()); }
            lineEnd();
        }
        private void function() {
            Token start = take(); advanced = true;
            if (functions.size() >= MAX_FUNCTIONS) throw start.error("A feature supports at most 32 functions");
            Token name = identifier("Expected a function name");
            if (functions.containsKey(name.text()) || records.containsKey(name.text())) throw name.error("Function is already declared");
            expect("("); List<Binding> parameters = new ArrayList<>(); Map<String, Binding> parameterScope = new HashMap<>();
            Map<Integer, ScriptValue> defaults = new HashMap<>(); Execution defaultBudget = new Execution();
            if (!matches(")")) do {
                Token parameter = identifier("Expected a parameter name");
                if (parameterScope.containsKey(parameter.text())) throw parameter.error("Duplicate function parameter");
                if (parameters.size() >= InvocationArguments.MAX_COUNT) throw parameter.error("A function supports at most 16 parameters");
                expect(":"); ScriptType type = declaredType();
                if (matches("=")) {
                    take(); Expression value = expression();
                    requireType(value, type, parameter, "Parameter default must match its declared type");
                    if (usesName(value)) throw parameter.error("Parameter defaults must be constant expressions without names or function calls");
                    defaults.put(parameters.size(), value.evaluate(defaultBudget));
                } else if (!defaults.isEmpty()) throw parameter.error("Required parameters must precede parameters with defaults");
                Binding binding = new Binding(parameter.text(), type, parameter, bindings++, false);
                parameters.add(binding); parameterScope.put(parameter.text(), binding);
                if (!matches(",")) break;
                take();
            } while (true);
            expect(")"); expect(":"); ScriptType result = declaredType();
            Function function = new Function(name, parameters, result, defaults);
            functions.put(name.text(), function); currentFunction = function;
            scopes.push(parameterScope); function.body = block(); scopes.pop(); currentFunction = null;
            if (result != ScriptType.UNIT && !returns(function.body)) throw name.error("Function must return " + result.name().toLowerCase(java.util.Locale.ROOT) + " on every path");
        }
        private boolean returns(List<Statement> body) {
            for (Statement statement : body) {
                if (statement instanceof Return) return true;
                if (statement instanceof Condition condition && returns(condition.yes()) && returns(condition.no())) return true;
            }
            return false;
        }
        private Token identifier(String reason) {
            Token token = require(Kind.NAME, reason);
            if (RESERVED.contains(token.text())) throw token.error("This keyword cannot be an identifier");
            return token;
        }
        private ScriptType listType(ScriptType element, Token token) {
            try { return ScriptType.list(element); } catch (IllegalArgumentException error) { throw token.error(error.getMessage()); }
        }
        private ScriptType mapSetType(ScriptType first, ScriptType second, Token token) {
            try { return second == null ? ScriptType.set(first) : ScriptType.map(first, second); }
            catch (IllegalArgumentException error) { throw token.error(error.getMessage()); }
        }
        private ScriptType declaredType() {
            Token token = require(Kind.NAME, "Expected text, integer, boolean or list<type>");
            if (token.text().equals("map") || token.text().equals("set")) {
                if (++expressionDepth > MAX_DEPTH) throw token.error("Type nesting exceeds 32");
                expect("<"); ScriptType first = declaredType(); ScriptType second = null;
                if (token.text().equals("map")) { expect(","); second = declaredType(); }
                expect(">"); expressionDepth--; advanced = true;
                return mapSetType(first, second, token);
            }
            if (token.text().equals("optional")) {
                if (++expressionDepth > MAX_DEPTH) throw token.error("Type nesting exceeds 32");
                expect("<"); ScriptType element = declaredType(); expect(">"); expressionDepth--;
                try { return ScriptType.optional(element); } catch (IllegalArgumentException error) { throw token.error(error.getMessage()); }
            }
            if (token.text().equals("list")) {
                if (++expressionDepth > MAX_DEPTH) throw token.error("ScriptType nesting exceeds 32");
                expect("<"); ScriptType element = declaredType(); expect(">"); expressionDepth--;
                advanced = true; return listType(element, token);
            }
            if (records.containsKey(token.text())) return records.get(token.text());
            return switch (token.text()) {
                case "text" -> ScriptType.TEXT; case "integer" -> ScriptType.INTEGER; case "boolean" -> ScriptType.BOOLEAN;
                case "world" -> ScriptType.WORLD; case "block" -> ScriptType.BLOCK; case "item" -> ScriptType.ITEM; case "uuid" -> ScriptType.UUID; case "location" -> ScriptType.LOCATION; case "unit" -> ScriptType.UNIT;
                default -> throw token.error("ScriptType must be text, integer or boolean");
            };
        }
        private Feature definition(String id, String version, String name, String permission, String sender, List<Feature.MessageAction> actions) {
            return new Feature(1, id, version, List.copyOf(capabilities), new Feature.Command(name, permission, sender, actions));
        }
        private CompiledFeature compiled(Feature feature, byte[] original, CompiledFeature.Program program, Object semantic) {
            try { return new CompiledFeature(feature, FeatureParser.hash(original), FeatureParser.hash(FeatureParser.JSON.writeValueAsBytes(semantic)), program); }
            catch (java.io.IOException error) { throw new AssertionError(error); }
        }

        private List<Statement> block() {
            expect("{");
            if (++blockDepth > MAX_DEPTH) throw previous().error("Block nesting exceeds 32");
            scopes.push(new HashMap<>()); newlines(); List<Statement> result = new ArrayList<>();
            while (!matches("}")) {
                if (peek().kind() == Kind.END) throw peek().error("Unclosed block. Add a closing brace.");
                if (++statements > MAX_STATEMENTS) throw peek().error("Statement limit exceeded (256)");
                if (matches("arg")) {
                    if (eventKind != null) throw peek().error("Event handlers cannot declare command arguments");
                    if (currentFunction != null || blockDepth != 1 || !result.isEmpty()) throw peek().error("Declare arguments at the start of the command block");
                    argument();
                } else result.add(statement());
                newlines();
            }
            take(); scopes.pop(); blockDepth--; return List.copyOf(result);
        }
        private void argument() {
            Token start = take();
            if (arguments.size() == InvocationArguments.MAX_COUNT) throw start.error("A command supports at most 16 arguments");
            Token name = require(Kind.NAME, "Expected an argument name");
            if (RESERVED.contains(name.text()) || scopes.peek().containsKey(name.text()))
                throw name.error("Argument names must be unique local identifiers");
            expect(":"); Token declared = require(Kind.NAME, "Expected argument type text, integer or boolean");
            ScriptType type = switch (declared.text()) {
                case "text" -> ScriptType.TEXT;
                case "integer" -> ScriptType.INTEGER;
                case "boolean" -> ScriptType.BOOLEAN;
                default -> throw declared.error("Argument type must be text, integer or boolean");
            };
            ScriptValue defaultValue = null;
            if (matches("=")) {
                take(); Expression value = expression();
                requireType(value, type, declared, "Argument default must match its declared type");
                if (usesName(value)) throw name.error("Argument defaults must be constant expressions");
                defaultValue = value.evaluate(new Execution());
                InvocationArguments.checked(List.of(defaultValue.value().toString()));
            } else if (arguments.stream().anyMatch(argument -> argument.defaultValue() != null)) {
                throw name.error("Required arguments must precede arguments with defaults");
            }
            lineEnd();
            Binding binding = new Binding(name.text(), type, name, bindings++, false);
            scopes.peek().put(name.text(), binding); arguments.add(new Argument(binding, defaultValue));
        }
        private Statement statement() {
            Token start = take();
            if (eventKind != null && !List.of("let", "send", "if", "cancel", "block_hearts", "replace_drop", "run_self", "set_damage_milli").contains(start.text()))
                throw start.error("Unsupported statement in a synchronous event handler");
            if (start.text().equals("set_damage_milli")) {
                if (!"entity_damage".equals(eventKind)) throw start.error("set_damage_milli requires an entity_damage handler");
                expect("("); Expression amount = expression(); expect(")");
                requireType(amount, ScriptType.INTEGER, start, "set_damage_milli requires an integer");
                capabilities.add("runtime.event.set_damage_milli");
                lineEnd(); return new SetDamage(amount, start);
            }
            if (start.text().equals("run_self") && eventKind != null) {
                if (!CompiledFeature.eventCanRunCommand(eventKind) || !eventCommandAcceptsNoArguments)
                    throw start.error("run_self requires an interaction handler and a command with no required arguments in this feature");
                expect("("); expect(")");
                capabilities.add("runtime.event.run_self");
                lineEnd(); return new RunOwnCommand(start);
            }
            if (start.text().equals("replace_drop")) {
                if (!"block_drop".equals(eventKind)) throw start.error("replace_drop requires a block_drop handler");
                expect("("); Expression item = expression(); expect(")");
                requireType(item, ScriptType.ITEM, start, "replace_drop requires an item descriptor");
                capabilities.add("runtime.event.replace_drop");
                lineEnd(); return new ReplaceDrop(item, start);
            }
            if (start.text().equals("block_hearts")) {
                if (!"block_break".equals(eventKind)) throw start.error("block_hearts requires a block_break handler");
                expect("("); Expression count = expression(); expect(")");
                requireType(count, ScriptType.INTEGER, start, "block_hearts requires an integer count");
                capabilities.add("runtime.event.block_hearts");
                lineEnd(); return new BlockHearts(count, start);
            }
            if (start.text().equals("cancel")) {
                if (eventKind == null || !CompiledFeature.cancellableEvent(eventKind)) throw start.error("cancel requires a cancellable event handler");
                capabilities.add("runtime.event.cancel");
                lineEnd(); return new Cancel(start);
            }
            if (start.text().equals("let") || start.text().equals("var")) {
                Token name = require(Kind.NAME, "Expected a local variable name after let");
                if (RESERVED.contains(name.text())) throw name.error("This keyword cannot be a variable name");
                if (scopes.peek().containsKey(name.text())) throw name.error("Variable is already declared in this block. Use a different name.");
                expect("="); Expression initializer = expression(); lineEnd();
                boolean mutable = start.text().equals("var"); advanced |= mutable;
                Binding binding = new Binding(name.text(), initializer.type(), name, bindings++, mutable); scopes.peek().put(name.text(), binding);
                return new Let(binding, initializer);
            }
            if (start.text().equals("set")) {
                Token name = require(Kind.NAME, "Expected a mutable local name"); Binding binding = lookup(name);
                if (!binding.mutable()) throw name.error("Cannot assign to an immutable binding. Declare a mutable local with var.");
                expect("="); Expression value = expression(); requireType(value, binding.type(), name, "Assignment must preserve the variable type");
                lineEnd(); advanced = true; return new Assign(binding, value, start);
            }
            if (start.text().equals("for")) {
                Token name = identifier("Expected a loop variable"); expect("in"); Expression collection = expression();
                if (!collection.type().isList() && !collection.type().isSet()) throw start.error("for expects a list or set; iterate maps through keys or values");
                Binding binding = new Binding(name.text(), collection.type().element(), name, bindings++, false);
                scopes.push(new HashMap<>()); scopes.peek().put(name.text(), binding);
                loopDepth++; List<Statement> body = block(); loopDepth--; scopes.pop(); advanced = true;
                return new For(binding, collection, body, start);
            }
            if (start.text().equals("every")) {
                Expression interval = expression(); expect("repeat"); Expression count = expression();
                requireType(interval, ScriptType.INTEGER, start, "every expects an integer tick interval");
                requireType(count, ScriptType.INTEGER, start, "every repeat expects an integer count");
                var timer = callables.descriptor("repeat_wait");
                if (timer == null || !timer.id().equals("scheduler.repeat")) throw start.error("Scheduled repeats are unavailable in this callable catalog");
                capabilities.addAll(timer.requiredCapabilities());
                advanced = true; hostRequired = true;
                loopDepth++; List<Statement> body = block(); loopDepth--;
                return new ScheduledLoop(callables, interval, count, body, start);
            }
            if (start.text().equals("while") || start.text().equals("repeat")) {
                boolean counted = start.text().equals("repeat"); Expression condition = expression();
                requireType(condition, counted ? ScriptType.INTEGER : ScriptType.BOOLEAN, start, counted ? "repeat expects an integer count" : "while expects a boolean condition");
                loopDepth++; List<Statement> body = block(); loopDepth--; advanced = true;
                return new Loop(condition, body, counted, start);
            }
            if (start.text().equals("break") || start.text().equals("continue")) {
                if (loopDepth == 0) throw start.error("break and continue require an enclosing loop");
                lineEnd(); return new Jump(start.text().equals("continue"), start);
            }
            if (start.text().equals("return")) {
                if (currentFunction == null) throw start.error("return requires an enclosing function");
                Expression value = currentFunction.result == ScriptType.UNIT && (peek().kind() == Kind.NEWLINE || matches("}")) ? new Literal(new ScriptValue(ScriptType.UNIT, ScriptValue.Unit.INSTANCE)) : expression(); requireType(value, currentFunction.result, start, "Return value must match the function result type");
                lineEnd(); return new Return(value, start);
            }
            if (start.text().equals("send")) {
                Expression value = expression(); requireType(value, ScriptType.TEXT, start, "send expects text; use text(value) for an integer or boolean"); lineEnd();
                return new Send(value, start);
            }
            if (start.text().equals("if")) {
                Expression condition = expression(); requireType(condition, ScriptType.BOOLEAN, start, "if expects a boolean condition");
                List<Statement> yes = block(); newlines(); List<Statement> no = List.of();
                if (matches("else")) { take(); no = block(); }
                return new Condition(condition, yes, no);
            }
            if (start.kind() == Kind.NAME && matches("(")) {
                index--; Expression call = expression(); requireType(call, ScriptType.UNIT, start, "Standalone calls must return unit"); lineEnd(); return new UnitCall(call);
            }
            throw start.error("Expected let, var, set, send, if, while, repeat, break, continue or return. Host calls require a supported API.");
        }
        private Binding lookup(Token token) {
            for (Map<String, Binding> scope : scopes) {
                Binding binding = scope.get(token.text()); if (binding != null) return binding;
            }
            throw token.error("Unknown variable '" + token.text() + "'. Declare it with let or var before use.");
        }
        private Expression expression() {
            if (++expressionDepth > MAX_DEPTH) throw peek().error("Expression nesting exceeds 32");
            Expression result = binary(1); expressionDepth--; return result;
        }
        private Expression binary(int minimum) {
            Expression left = unary();
            while (precedence(peek().text()) >= minimum) {
                Token operator = take(); int priority = precedence(operator.text());
                Expression right = binary(priority + 1); ScriptType type;
                switch (operator.text()) {
                    case "&&", "||" -> {
                        requireType(left, ScriptType.BOOLEAN, operator, "Boolean operators require booleans");
                        requireType(right, ScriptType.BOOLEAN, operator, "Boolean operators require booleans"); type = ScriptType.BOOLEAN;
                    }
                    case "==", "!=" -> {
                        if (!left.type().equals(right.type())) throw operator.error("Equality requires values of the same type"); type = ScriptType.BOOLEAN;
                    }
                    case "+" -> {
                        if (!left.type().equals(right.type()) || left.type() != ScriptType.INTEGER && left.type() != ScriptType.TEXT) throw operator.error("+ requires two integers or two text values. Use text(value) explicitly.");
                        type = left.type();
                    }
                    default -> {
                        requireType(left, ScriptType.INTEGER, operator, "This operator requires integers");
                        requireType(right, ScriptType.INTEGER, operator, "This operator requires integers");
                        type = List.of("<", "<=", ">", ">=").contains(operator.text()) ? ScriptType.BOOLEAN : ScriptType.INTEGER;
                    }
                }
                left = node(new Binary(left, operator, right, type), operator);
            }
            return left;
        }
        private Expression unary() {
            if (peek().kind() == Kind.SYMBOL && (matches("!") || matches("-"))) {
                Token operator = take();
                if (operator.text().equals("-") && peek().kind() == Kind.NUMBER) {
                    Token number = take();
                    try { return node(new Literal(new ScriptValue(ScriptType.INTEGER, Long.parseLong("-" + number.text()))), number); }
                    catch (NumberFormatException error) { throw number.error("Integer literal exceeds signed 64-bit bounds"); }
                }
                if (++expressionDepth > MAX_DEPTH) throw operator.error("Expression nesting exceeds 32");
                Expression operand = unary(); expressionDepth--;
                ScriptType type = operator.text().equals("!") ? ScriptType.BOOLEAN : ScriptType.INTEGER;
                requireType(operand, type, operator, "Unary operator has the wrong operand type");
                return node(new Unary(operator, operand, type), operator);
            }
            Expression value = primary();
            while (matches("[") || matches(".")) {
                Token token = take();
                if (token.text().equals(".")) {
                    Token field = require(Kind.NAME, "Expected a record field name");
                    ScriptType type = value.type().fields().get(field.text());
                    if (type == null) throw field.error("Unknown record field '" + field.text() + "'");
                    value = node(new Field(value, field.text(), type, field), field);
                } else {
                    requireList(value, token); Expression index = expression(); expect("]");
                    requireType(index, ScriptType.INTEGER, token, "List index must be an integer");
                    value = node(new Index(value, index, token), token);
                }
                advanced = true;
            }
            return value;
        }
        private void requireList(Expression value, Token token) {
            if (!value.type().isList()) throw token.error("Expected a list value");
        }
        private Expression primary() {
            Token token = take();
            if (eventKind != null && (List.of("[", "{", "list", "map", "set").contains(token.text())))
                throw token.error("Synchronous event handlers support only scalar expressions");
            if (records.containsKey(token.text()) && matches("(")) {
                if (eventKind != null) throw token.error("Synchronous event handlers support only scalar expressions");
                take(); ScriptType type = records.get(token.text()); var values = new ArrayList<Expression>();
                for (var field : type.fields().entrySet()) {
                    if (!values.isEmpty()) expect(",");
                    Expression value = expression(); requireType(value, field.getValue(), token, "Record field '" + field.getKey() + "' has the wrong type"); values.add(value);
                }
                expect(")"); advanced = true; return node(new RecordValue(type, List.copyOf(values), token), token);
            }
            if (token.text().equals("inside_region") && matches("(") && !functions.containsKey("inside_region")) {
                if (eventKind != null) throw token.error("Synchronous event handlers support only scalar expressions");
                take(); Expression point = expression(); requireType(point, ScriptType.LOCATION, token, "Region point must be a location");
                var corners = new ArrayList<Expression>();
                for (int i = 0; i < 6; i++) { expect(","); Expression bound = expression(); requireType(bound, ScriptType.INTEGER, token, "Region bounds must be integers"); corners.add(bound); }
                expect(")"); advanced = true;
                return node(new InsideRegion(point, List.copyOf(corners), token), token);
            }
            if (token.text().equals("custom_item") && matches("(") && !functions.containsKey("custom_item")) {
                if (eventKind != null && !eventKind.equals("block_drop")) throw token.error("Event item descriptors require block_drop");
                take(); Expression id = expression(); expect(","); Expression material = expression(); expect(","); Expression name = expression(); expect(","); Expression amount = expression();
                Expression model = null;
                if (matches(",")) { take(); model = expression(); requireType(model, ScriptType.TEXT, token, "Item model must be text"); }
                expect(")");
                requireType(id, ScriptType.TEXT, token, "Custom item id must be text");
                requireType(material, ScriptType.TEXT, token, "Item material must be text");
                requireType(name, ScriptType.TEXT, token, "Custom item name must be text");
                requireType(amount, ScriptType.INTEGER, token, "Item amount must be integer");
                advanced = true;
                return node(new CustomItemValue(currentFeatureId, id, material, name, amount, model, token), token);
            }
            if (token.text().equals("item") && matches("(") && !functions.containsKey("item")) {
                if (eventKind != null && !eventKind.equals("block_drop")) throw token.error("Event item descriptors require block_drop");
                take(); Expression material = expression(); expect(","); Expression amount = expression(); expect(")");
                requireType(material, ScriptType.TEXT, token, "Item material must be text");
                requireType(amount, ScriptType.INTEGER, token, "Item amount must be integer");
                advanced = true;
                return node(new ItemValue(material, amount, token), token);
            }
            if (token.text().equals("{")) {
                if (matches("}")) throw token.error("Empty maps require map<key,value>()");
                List<Expression> elements = new ArrayList<>(); ScriptType key = null, valueType = null;
                do {
                    if (elements.size() >= MAX_COLLECTION * 2) throw token.error("Map exceeds 256 entries");
                    Expression keyValue = expression(); expect(":"); Expression value = expression();
                    if (key == null) { key = keyValue.type(); valueType = value.type(); }
                    requireType(keyValue, key, token, "Map keys must have the same type");
                    requireType(value, valueType, token, "Map values must have the same type");
                    elements.add(keyValue); elements.add(value);
                    if (!matches(",")) break; take();
                } while (true);
                expect("}"); advanced = true;
                return node(new MapSetValue(mapSetType(key, valueType, token), List.copyOf(elements), token), token);
            }
            if ((token.text().equals("map") || token.text().equals("set")) && matches("<") && scopes.stream().noneMatch(scope -> scope.containsKey(token.text()))) {
                expect("<"); ScriptType first = declaredType(); ScriptType second = null;
                if (token.text().equals("map")) { expect(","); second = declaredType(); }
                expect(">"); expect("("); expect(")"); advanced = true;
                return node(new MapSetValue(mapSetType(first, second, token), List.of(), token), token);
            }
            if (token.text().equals("set") && matches("(") && !functions.containsKey("set")) {
                take(); List<Expression> elements = new ArrayList<>(); ScriptType element = null;
                if (matches(")")) throw token.error("Empty sets require set<type>()");
                do {
                    if (elements.size() >= MAX_COLLECTION) throw token.error("Set exceeds 256 elements");
                    Expression value = expression(); if (element == null) element = value.type();
                    requireType(value, element, token, "Set elements must have the same type"); elements.add(value);
                    if (!matches(",")) break; take();
                } while (true);
                expect(")"); advanced = true;
                return node(new MapSetValue(mapSetType(element, null, token), List.copyOf(elements), token), token);
            }
            if (List.of("put", "get", "contains_key", "keys", "values", "remove", "add", "contains", "length").contains(token.text()) && matches("(") && !functions.containsKey(token.text())) {
                take(); Expression collection = expression();
                if (collection.type().isList() && token.text().equals("length")) {
                    expect(")"); advanced = true; return node(new ListOperation(collection, null, token), token);
                }
                boolean map = collection.type().isMap(), set = collection.type().isSet();
                if (!map && !set) throw token.error("Expected a map or set value");
                String name = token.text();
                if (map && List.of("add", "contains").contains(name) || set && List.of("put", "get", "contains_key", "keys", "values").contains(name)) throw token.error("Operation does not support this collection type");
                List<Expression> args = new ArrayList<>(); args.add(collection);
                if (!List.of("keys", "values", "length").contains(name)) {
                    expect(","); Expression key = expression();
                    requireType(key, map ? collection.type().key() : collection.type().element(), token, "Collection key or element has the wrong type"); args.add(key);
                }
                if (name.equals("put")) {
                    expect(","); Expression value = expression(); requireType(value, collection.type().element(), token, "Map value has the wrong type"); args.add(value);
                }
                expect(")"); ScriptType result = switch (name) {
                    case "length" -> ScriptType.INTEGER;
                    case "contains", "contains_key" -> ScriptType.BOOLEAN;
                    case "get" -> ScriptType.optional(collection.type().element());
                    case "keys" -> listType(collection.type().key(), token);
                    case "values" -> listType(collection.type().element(), token);
                    default -> collection.type();
                };
                advanced = true; return node(new CollectionOperation(name, result, List.copyOf(args), token), token);
            }
            if (token.text().equals("[")) {
                if (matches("]")) throw token.error("Empty lists require list<type>()");
                List<Expression> elements = new ArrayList<>(); ScriptType element = null;
                do {
                    if (elements.size() >= MAX_COLLECTION) throw token.error("List exceeds 256 elements");
                    Expression value = expression();
                    if (element == null) element = value.type();
                    requireType(value, element, token, "List elements must have the same type"); elements.add(value);
                    if (!matches(",")) break; take();
                } while (true);
                expect("]"); advanced = true;
                return node(new ListValue(listType(element, token), List.copyOf(elements)), token);
            }
            if (token.text().equals("list") && matches("<") && scopes.stream().noneMatch(scope -> scope.containsKey("list"))) {
                expect("<"); ScriptType element = declaredType(); expect(">"); expect("("); expect(")"); advanced = true;
                return node(new ListValue(listType(element, token), List.of()), token);
            }
            if ((token.text().equals("length") || token.text().equals("append")) && matches("(") && !functions.containsKey(token.text())) {
                take(); Expression collection = expression(); requireList(collection, token); Expression value = null;
                if (token.text().equals("append")) {
                    expect(","); value = expression(); requireType(value, collection.type().element(), token, "Appended value must match the list element type");
                }
                expect(")"); advanced = true; return node(new ListOperation(collection, value, token), token);
            }
            if ((token.text().equals("is_some") || token.text().equals("unwrap")) && matches("(")) {
                take(); Expression operand = expression(); expect(")");
                if (operand.type().kind() != ScriptType.Kind.OPTIONAL) throw token.error("Expected an optional value");
                advanced = true; return node(new OptionalOperation(operand, token.text().equals("unwrap"), token), token);
            }
            if (token.kind() == Kind.STRING) return node(new Literal(new ScriptValue(ScriptType.TEXT, token.text())), token);
            if (token.kind() == Kind.NUMBER) {
                try { return node(new Literal(new ScriptValue(ScriptType.INTEGER, Long.parseLong(token.text()))), token); }
                catch (NumberFormatException error) { throw token.error("Integer literal exceeds signed 64-bit bounds"); }
            }
            if (token.text().equals("true") || token.text().equals("false")) return node(new Literal(new ScriptValue(ScriptType.BOOLEAN, Boolean.parseBoolean(token.text()))), token);
            if (token.text().equals("(")) { Expression result = expression(); expect(")"); return result; }
            if (token.text().equals("text")) {
                expect("("); Expression value = expression(); expect(")"); if (!List.of(ScriptType.INTEGER, ScriptType.BOOLEAN, ScriptType.TEXT).contains(value.type())) throw token.error("text expects an integer, boolean or text value"); return node(new AsText(value, token), token);
            }
            if (token.kind() == Kind.NAME) {
                if (matches("(")) {
                    if (eventKind != null) throw token.error("Function and host calls are unavailable in synchronous event handlers");
                    Function function = functions.get(token.text());
                    if (function == null && callables.descriptor(token.text()) != null) {
                        var descriptor = callables.descriptor(token.text()); take(); List<Expression> values = new ArrayList<>();
                        if (!matches(")")) do {
                            if (values.size() >= descriptor.parameters().size()) throw token.error("Too many native call arguments");
                            Expression value = expression();
                            if (CallableRegistry.typedState(descriptor) && values.size() == CallableRegistry.stateTypeArgument(descriptor)) {
                                try { descriptor = CallableRegistry.specialize(descriptor, value.type()); }
                                catch (IllegalArgumentException invalid) { throw token.error(invalid.getMessage()); }
                            }
                            requireType(value, descriptor.parameters().get(values.size()), token, "Native call argument has the wrong type"); values.add(value);
                            if (!matches(",")) break; take();
                        } while (true);
                        expect(")"); if (values.size() != descriptor.parameters().size()) throw token.error("Missing native call argument");
                        capabilities.addAll(descriptor.requiredCapabilities()); advanced = true; hostRequired = true;
                        return node(new NativeCall(callables, descriptor, List.copyOf(values), token), token);
                    }
                    if (function == null) throw token.error("Unknown function '" + token.text() + "'. Declare it before use.");
                    take(); List<Expression> values = new ArrayList<>();
                    if (!matches(")")) do {
                        if (values.size() >= function.parameters.size()) throw token.error("Too many function arguments");
                        Expression value = expression(); requireType(value, function.parameters.get(values.size()).type(), token, "Function argument has the wrong type");
                        values.add(value);
                        if (!matches(",")) break;
                        take();
                    } while (true);
                    expect(")");
                    if (values.size() < function.parameters.size() - function.defaults.size()) throw token.error("Missing function argument");
                    return node(new Call(function, List.copyOf(values), token), token);
                }
                return node(new Name(lookup(token), token), token);
            }
            throw token.error("Expected an integer, boolean, quoted text, variable or parenthesized expression");
        }
        private Expression node(Expression value, Token token) {
            if (++nodes > MAX_NODES) throw token.error("Expression node limit exceeded (2048)");
            if (value.depth() > MAX_DEPTH) throw token.error("Expression depth exceeds 32. Split the expression into local bindings.");
            return value;
        }
        private int precedence(String operator) {
            return switch (operator) {
                case "||" -> 1; case "&&" -> 2; case "==", "!=" -> 3;
                case "<", "<=", ">", ">=" -> 4; case "+", "-" -> 5; case "*", "/", "%" -> 6; default -> 0;
            };
        }
        private String logicalId() {
            Token start = require(Kind.NAME, "Expected a lowercase logical ID"); StringBuilder id = new StringBuilder(start.text());
            while (matches("-")) {
                take(); Token part = take();
                if (part.kind() != Kind.NAME && part.kind() != Kind.NUMBER) throw part.error("Expected an ID segment after hyphen");
                id.append('-').append(part.text());
                // A logical ID permits digit-leading segments, while expression identifiers cannot start with a digit.
                if (part.kind() == Kind.NUMBER && peek().kind() == Kind.NAME && peek().line() == part.line()
                    && peek().column() == part.column() + part.text().length()) id.append(take().text());
            }
            try { FeatureParser.requireId(id.toString()); }
            catch (ValidationException error) { throw start.error(error.reason()); }
            return id.toString();
        }
        private void bounded(Token token, int max, String field) {
            if (token.text().isEmpty() || token.text().length() > max) throw token.error(field + " must contain 1.." + max + " characters");
        }
        private void requireType(Expression value, ScriptType type, Token token, String reason) { if (!value.type().equals(type)) throw token.error(reason); }
        private void lineEnd() {
            if (peek().kind() == Kind.NEWLINE) { newlines(); return; }
            if (matches("}") || peek().kind() == Kind.END) return;
            throw peek().error("Expected the end of this statement. Put the next statement on a new line.");
        }
        private void newlines() { while (peek().kind() == Kind.NEWLINE) take(); }
        private void expect(String text) { Token token = take(); if (!token.text().equals(text)) throw token.error("Expected '" + text + "'"); }
        private Token require(Kind kind, String reason) { Token token = take(); if (token.kind() != kind) throw token.error(reason); return token; }
        private boolean matches(String text) { return peek().text().equals(text); }
        private Token previous() { return tokens.get(Math.max(0, index - 1)); }
        private Token peek() { return tokens.get(Math.min(index, tokens.size() - 1)); }
        private Token take() { Token token = peek(); if (index < tokens.size() - 1) index++; return token; }
    }
}
