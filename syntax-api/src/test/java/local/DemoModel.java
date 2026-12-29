package local;

import dev.codetui.syntax.ai.Job.Task;
import dev.codetui.syntax.ai.Provider;
import dev.codetui.syntax.quota.Ledger;
import dev.codetui.syntax.quota.Settlement.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class DemoModel implements Provider {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String SAMPLE = "The young engineer fixed the broken printer this morning.";
    private record Part(int startToken,int endToken,String role,String translation) {}
    private static final List<Part> GOLD = List.of(new Part(0,2,"SUBJECT","那位年轻工程师"),
            new Part(3,3,"PREDICATE","修好了"),new Part(4,6,"OBJECT","那台坏打印机"),
            new Part(7,8,"ADVERBIAL","今天早上"));

    public Plan prepare(Task task, String prompt) {
        return new Plan(new Ledger.Bounds(1,0,131072,0,100), (fallback, delta) -> {
            String result = answer(task,prompt);
            int size = result.getBytes(UTF_8).length;
            if (size>131072) throw new IllegalArgumentException();
            delta.accept(result);
            return new Outcome(Kind.USED,new Usage(prompt.getBytes(UTF_8).length,size,0),true);
        });
    }

    // TemplateCatalog compact JSON slots occupy one line, even with escaped newlines.
    private JsonNode slot(String prompt,String label) {
        int index = prompt.indexOf(label);
        if (index<0) throw new IllegalArgumentException();
        return JSON.readTree(prompt.substring(index+label.length()).stripLeading().lines().findFirst().orElseThrow());
    }

    private String answer(Task task,String prompt) {
        if (task==Task.CHAT) return "本地模拟：示例句的主语是 The young engineer，谓语 fixed 用一般过去时表示已经完成的动作。";
        if (task==Task.DETAIL || task==Task.SENTENCE_DETAILS) {
            var sentence = slot(prompt,"Selected sentence:");
            var ranges = JSON.readTree(prompt.substring(prompt.lastIndexOf('\n')+1));
            if (task==Task.DETAIL) return JSON.writeValueAsString(detail(sentence,ranges));
            return JSON.writeValueAsString(Map.of("details",ranges.valueStream().map(r -> detail(sentence,r)).toList()));
        }
        var answers = new ArrayList<Object>();
        if (task==Task.CORE || task==Task.REPAIR && prompt.contains("Original sentence IDs and Tokens:")) {
            for (var s : slot(prompt,task==Task.CORE?"Numbered sentence requests:":"Original sentence IDs and Tokens:"))
                answers.add(core(s));
        } else answers.add(core(slot(prompt,"Sentence and Tokens:")));
        return JSON.writeValueAsString(Map.of("sentences",answers));
    }

    private Object core(JsonNode s) {
        var parts = new ArrayList<Part>();
        if (SAMPLE.equals(s.get("text").asString())) parts.addAll(GOLD);
        else {
            var tokens = s.get("tokens");
            int last = tokens.size()-1;
            while (last>=0 && tokens.get(last).path("punctuation").asBoolean(false)) last--;
            if (last>=0) parts.add(new Part(0,last,"FRAGMENT_HEAD","本地模拟片段"));
        }
        return Map.of("sentenceId",s.get("sentenceId"),"components",parts);
    }

    private Object detail(JsonNode sentence,JsonNode focus) {
        int start = focus.get("startToken").asInt(), end = focus.get("endToken").asInt();
        String gloss = GOLD.stream().filter(p -> SAMPLE.equals(sentence.get("text").asString())
                && p.startToken==start && p.endToken==end).map(Part::translation).findFirst().orElse("模拟释义");
        String note = "本地模拟：示例中 fixed 是过去式，this morning 表示时间。";
        return Map.of("sentenceId",sentence.get("sentenceId"),"focus",focus,"grammarPoints",List.of("一般过去时"),
                "explanation",note,"structures",List.of(Map.of("startToken",start,"endToken",end,
                        "role","句子成分","explanation",note,"translation",gloss)));
    }
}
