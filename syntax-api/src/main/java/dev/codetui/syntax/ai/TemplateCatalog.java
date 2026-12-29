package dev.codetui.syntax.ai;

import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.codetui.syntax.ai.Job.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Trusted classpath layouts only. Never scan substituted text for placeholders. */
public final class TemplateCatalog {
    private static final Pattern SLOT = Pattern.compile("\\{\\{([a-z]+)}}");
    private final Map<Task, String> layouts = new EnumMap<>(Task.class);
    private final String correctionRepair;

    static String resource(String name) {
        try (var stream = TemplateCatalog.class.getResourceAsStream("/shared-prompts/v1/" + name)) {
            if (stream == null) throw new IllegalStateException(name);
            return new String(stream.readAllBytes(), UTF_8).replace("\r\n", "\n");
        } catch (IOException e) { throw new IllegalStateException(name, e); }
    }

    public TemplateCatalog() {
        for (var task : Task.values()) layouts.put(task, resource(task.route + ".txt").stripTrailing());
        var repairs = layouts.get(Task.REPAIR).split("\n%%correction-repair%%\n", -1);
        if (repairs.length != 2) throw new IllegalStateException("repair layout");
        layouts.put(Task.REPAIR, repairs[0]);
        correctionRepair = repairs[1];
    }

    private static String fill(String layout, Map<String, String> values) {
        return SLOT.matcher(layout).replaceAll(m -> Matcher.quoteReplacement(Objects.requireNonNull(values.get(m.group(1)))));
    }

    private static String compact(Object value) { return JSON.writeValueAsString(value); }

    private static Object sentence(Sentence sentence) {
        var result = JSON.createObjectNode().put("sentenceId", sentence.sentenceId()).put("text", sentence.text());
        var tokens = result.putArray("tokens");
        for (var t : sentence.tokens()) {
            var token = tokens.addObject().put("id", t.id()).put("text", t.text());
            if (t.punctuation()) token.put("punctuation", true);
        }
        return result;
    }

    private static String sentences(List<Sentence> list) {
        return compact(list.stream().map(TemplateCatalog::sentence).toList());
    }

    private String correction(Correction p) {
        return fill(layouts.get(Task.CORRECTION), Map.of("sentence", compact(sentence(p.sentence())),
                "core", compact(p.core()), "feedback", p.feedback()));
    }

    String coreFloor() {
        return fill(layouts.get(Task.CORE),Map.of("sentences","[]"));
    }

    public String render(Job job) {
        var layout = layouts.get(job.task());
        return switch (job.payload()) {
            case Core p -> fill(layout, Map.of("sentences", sentences(p.sentences())));
            case Detail p -> fill(layout, Map.of("sentence", compact(sentence(p.sentence())),
                    "core", compact(p.core()), "focus", compact(p.focus())));
            case SentenceDetails p -> fill(layout, Map.of("sentence", compact(sentence(p.sentence())),
                    "core", compact(p.core()), "focuses", compact(p.focuses())));
            case Correction p -> correction(p);
            case Chat p -> {
                var s = p.surroundings() == null ? new Surroundings(null, null, null) : p.surroundings();
                yield fill(layout, Map.of("sentence", compact(sentence(p.sentence())), "core", compact(p.core()),
                        "before", Objects.toString(s.before(), "none"), "current", Objects.toString(s.current(), "none"),
                        "after", Objects.toString(s.after(), "none"), "history", compact(p.history()), "question", p.question()));
            }
            case Repair p -> {
                var ids = p.groups().stream().map(Group::sentenceId).toList();
                var failed = p.sentences().stream().filter(s -> ids.contains(s.sentenceId())).toList();
                yield fill(layout, Map.of("sentences", sentences(failed), "groups", compact(p.groups()), "invalid", subset(p, job.client())));
            }
            case CorrectionRepair p -> {
                var result = modelResult(p.raw());
                yield fill(correctionRepair, Map.of("correction", correction(p.correction()),
                        "errors", compact(p.errors()), "invalid", result == null ? p.raw() : compact(result)));
            }
        };
    }
}
