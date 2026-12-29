package dev.codetui.syntax.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Only parse constructs jobs. Transport must pass the original body, not a rebound map. */
public final class Job {
    public enum Task {
        CORE("core"), DETAIL("detail"), SENTENCE_DETAILS("sentence-details"),
        CORRECTION("correction"), REPAIR("repair"), CHAT("chat");
        final String route;
        Task(String route) { this.route = route; }
    }

    public sealed interface Payload permits Core, Detail, SentenceDetails, Correction, Chat, Repair, CorrectionRepair {}
    public record Core(List<Sentence> sentences) implements Payload {}
    public record Detail(Sentence sentence, Analysis core, Range focus) implements Payload {}
    public record SentenceDetails(Sentence sentence, Analysis core, List<Range> focuses) implements Payload {}
    public record Correction(Sentence sentence, Analysis core, String feedback) implements Payload {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Chat(Sentence sentence, Analysis core, Surroundings surroundings, List<Turn> history, String question) implements Payload {}
    public record Repair(UUID originalRequestId, UUID previousRequestId, List<Sentence> sentences,
                         String raw, List<Group> groups) implements Payload {}
    public record CorrectionRepair(UUID originalRequestId, UUID previousRequestId, Correction correction,
                                   String raw, List<Issue> errors) implements Payload {}
    public record Sentence(String sentenceId, String text, List<Token> tokens) {}
    public record Token(int id, String text, int start, int end, String leadingWhitespace, boolean punctuation) {}
    public record Analysis(int schemaVersion, String sentenceId, List<Component> components, String modelProfileId) {}
    public record Component(int startToken, int endToken, String role, String translation) {}
    public record Range(int startToken, int endToken) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Surroundings(String before, String current, String after) {}
    public record Turn(String role, String content) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Group(String sentenceId, Integer rawOccurrence, String kind, List<Issue> errors) {}
    public record Issue(String path, String message) {}

    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final JsonNode CONTRACT = JSON.readTree(TemplateCatalog.resource("contracts.json"));
    private static final Pattern GAP = Pattern.compile("[\\t-\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]*");
    static final class UnsupportedVersion extends IllegalArgumentException {}
    public enum Client { CHROME, IDEA, ADMIN }
    private final Client client;
    private final Task task;
    private final int templateVersion;
    private final String body;
    private final Class<? extends Payload> type;

    public Client client() { return client; }

    private Job(Client client, Task task, int version, String body, Class<? extends Payload> type) {
        this.client = client;
        this.task = task;
        this.templateVersion = version;
        this.body = body;
        this.type = type;
    }

    public Task task() { return task; }
    public int templateVersion() { return templateVersion; }
    // Fresh copy: caller mutations must not change the prompt after cost estimation.
    public Payload payload() { return JSON.readValue(body, type); }

    public static Job parse(Client client, String route, String body) {
        require(client != null && (client!=Client.ADMIN || "core".equals(route)) && !(client == Client.IDEA && "sentence-details".equals(route)));
        require(body != null && body.length() <= 262144 && body.getBytes(UTF_8).length <= 262144);
        Task task = Arrays.stream(Task.values()).filter(t -> t.route.equals(route)).findFirst()
                .orElseThrow(IllegalArgumentException::new);
        try {
            var root = JSON.readTree(body);
            bounds(root, 0);
            require(root.isObject() && root.size() == 3 && root.path("contract").equals(JSON.valueToTree(1)));
            String key = task == Task.DETAIL || task == Task.SENTENCE_DETAILS ? "detailPromptVersion" : "corePromptVersion";
            if (!CONTRACT.get(key).equals(root.path("templateVersion"))) throw new UnsupportedVersion();
            var data = root.path("payload");
            require(data.isObject());
            Class<? extends Payload> type = switch (task) {
                case CORE -> Core.class;
                case DETAIL -> Detail.class;
                case SENTENCE_DETAILS -> SentenceDetails.class;
                case CORRECTION -> Correction.class;
                case CHAT -> Chat.class;
                case REPAIR -> data.has("correction") ? CorrectionRepair.class : Repair.class;
            };
            var job = new Job(client, task, CONTRACT.get(key).asInt(), data.toString(), type);
            var dto = job.payload();
            // Reject coercions, missing primitives, explicit null and noncanonical UUIDs.
            require(data.equals(JSON.valueToTree(dto)));
            job.validate(dto);
            return job;
        } catch (JacksonException | NullPointerException e) {
            throw new IllegalArgumentException("Invalid job");
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid job");
    }

    private static void bounds(JsonNode node, int depth) {
        require(depth <= 16 && node.size() <= 1024);
        if (node.isString()) require(UTF_8.newEncoder().canEncode(node.asString()));
        if (node.isContainer()) for (var child : node) bounds(child, depth + 1);
    }

    private static void text(String s, int max) {
        require(s.length() <= max && !GAP.matcher(s).matches());
    }

    private static void sentence(Sentence s) {
        text(s.sentenceId, 128);
        text(s.text, 16384);
        require(!s.tokens.isEmpty());
        int offset = 0, id = 0;
        for (Token token : s.tokens) {
            text(token.text, 2048);
            require(token.id == id++ && GAP.matcher(token.leadingWhitespace).matches());
            require(token.start == offset + token.leadingWhitespace.length() && token.end == token.start + token.text.length());
            require(s.text.startsWith(token.leadingWhitespace + token.text, offset));
            offset = token.end;
        }
        require(offset == s.text.length());
    }

    private static Set<String> batch(List<Sentence> sentences) {
        require(!sentences.isEmpty() && sentences.size() <= CONTRACT.get("maxSentencesPerRequest").asInt());
        var ids = new HashSet<String>();
        for (var s : sentences) {
            sentence(s);
            require(ids.add(s.sentenceId));
        }
        return ids;
    }

    private static void verified(Sentence s, Analysis a) {
        sentence(s);
        require(a.schemaVersion == CONTRACT.get("coreSchemaVersion").asInt() && s.sentenceId.equals(a.sentenceId));
        require("official".equals(a.modelProfileId) && !a.components.isEmpty());
        int next = 0;
        for (var c : a.components) {
            require(c.startToken >= next && c.endToken >= c.startToken && c.endToken < s.tokens.size());
            while (next < c.startToken) require(s.tokens.get(next++).punctuation);
            require(s.tokens.subList(c.startToken, c.endToken + 1).stream().anyMatch(t -> !t.punctuation));
            next = c.endToken + 1;
            require(CONTRACT.get("roles").valueStream().anyMatch(r -> r.get("role").asString().equals(c.role)));
            text(c.translation, 2000);
        }
        while (next < s.tokens.size()) require(s.tokens.get(next++).punctuation);
    }

    private static void focuses(Analysis core, List<Range> ranges) {
        require(!ranges.isEmpty() && new HashSet<>(ranges).size() == ranges.size());
        for (var f : ranges) require(f.startToken <= f.endToken && core.components.stream()
                .anyMatch(c -> c.startToken <= f.startToken && c.endToken >= f.endToken));
    }

    private void validate(Payload payload) {
        switch (payload) {
            case Core p -> batch(p.sentences);
            case Detail p -> { verified(p.sentence, p.core); focuses(p.core, List.of(p.focus)); }
            case SentenceDetails p -> { verified(p.sentence, p.core); focuses(p.core, p.focuses); }
            case Correction p -> { verified(p.sentence, p.core); text(p.feedback, 2000); }
            case Chat p -> {
                verified(p.sentence, p.core);
                text(p.question, 2000);
                if (p.surroundings != null) {
                    var s = p.surroundings;
                    require((s.before == null || s.before.length() <= 1200) && (s.current == null || s.current.length() <= 4000)
                            && (s.after == null || s.after.length() <= 800));
                }
                require(p.history.size() <= 6 && p.history.stream().mapToInt(t -> t.content.length()).sum() <= 8000);
                for (var turn : p.history) {
                    require(Set.of("user", "assistant").contains(turn.role));
                    text(turn.content, 8000);
                }
            }
            case Repair p -> {
                require(p.originalRequestId != null && p.previousRequestId != null);
                subset(p, client);
            }
            case CorrectionRepair p -> {
                require(p.originalRequestId != null && p.originalRequestId.equals(p.previousRequestId));
                validate(p.correction);
                issues(p.errors);
                modelResult(p.raw);
            }
        }
    }

    private static void issues(List<Issue> errors) {
        require(!errors.isEmpty() && errors.size() <= 64);
        for (var e : errors) {
            require(e.path.length() <= 256);
            text(e.message, 1024);
        }
    }

    static JsonNode modelResult(String raw) {
        text(raw, 131072);
        // Only model output may contain multiple roots. Check each before falling back to raw.
        var reader = JSON.reader().without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        try (var parser = JSON.createParser(raw)) {
            JsonNode result = reader.readTree(parser);
            bounds(result, 0);
            while (parser.nextToken() != null) {
                bounds(reader.readTree(parser), 0);
                result = null;
            }
            return result;
        } catch (tools.jackson.core.exc.StreamReadException e) { return null; }
    }

    // Only extract from the previous response. Ownership and digest checks belong to the ledger.
    static String subset(Repair p, Client client) {
        var ids = batch(p.sentences);
        require(!p.groups.isEmpty() && p.groups.size() <= 64);
        var result = modelResult(p.raw);
        var failed = new HashSet<String>();
        var seen = new HashSet<String>();
        for (var g : p.groups) {
            require(ids.contains(g.sentenceId));
            failed.add(g.sentenceId);
            issues(g.errors);
            int count = 0;
            if (result != null && result.path("sentences").isArray()) {
                for (var entry : result.get("sentences")) if (g.sentenceId.equals(entry.path("sentenceId").stringValue())) count++;
            }
            require(seen.add(g.sentenceId + ":" + g.rawOccurrence));
            require(switch (g.kind) {
                case "missing" -> g.rawOccurrence == null && count == 0;
                case "invalid" -> count > 0 && g.rawOccurrence == 0;
                case "duplicate" -> g.rawOccurrence > 0 && g.rawOccurrence < count;
                default -> false;
            });
        }
        if (result == null) {
            require(failed.equals(ids));
            return p.raw;
        }
        if (client == Client.IDEA && !result.path("sentences").isArray()) return "{}";
        var subset = JSON.createObjectNode();
        var entries = subset.putArray("sentences");
        if (result.path("sentences").isArray()) for (var entry : result.get("sentences")) {
            if (failed.contains(entry.path("sentenceId").stringValue())) entries.add(entry);
        }
        return subset.toString();
    }
}
