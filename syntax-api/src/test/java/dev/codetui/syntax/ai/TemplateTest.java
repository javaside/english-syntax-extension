package dev.codetui.syntax.ai;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class TemplateTest {
    private final JsonMapper json = new JsonMapper();
    private final TemplateCatalog catalog = new TemplateCatalog();

    @Test void goldenParity() throws Exception {
        var fixture = json.readTree(Files.readString(Path.of("../shared-fixtures/official-ai-v1.json")));
        assertTrue(fixture.get("vectors").size() >= 7);
        for (var vector : fixture.get("vectors")) {
            var job = Job.parse(Job.Client.CHROME, vector.get("task").asString(), vector.get("request").toString());
            assertEquals(vector.get("expected").asString(), catalog.render(job), vector.get("name").asString());
        }
    }

    private tools.jackson.databind.node.ObjectNode request(String name) throws Exception {
        var fixture = json.readTree(Files.readString(Path.of("../shared-fixtures/official-ai-v1.json")));
        for (var v : fixture.get("vectors")) if (name.equals(v.get("name").asString()))
            return (tools.jackson.databind.node.ObjectNode) v.get("request");
        throw new AssertionError(name);
    }

    private void reject(String route, String body) {
        assertThrows(IllegalArgumentException.class, () -> Job.parse(Job.Client.CHROME, route, body));
    }

    @Test void rejectsCoercionsUnknownFieldsAndOutOfBoundsData() throws Exception {
        for (String route : new String[]{"core", "detail", "sentence-details", "correction", "repair", "chat"}) {
            var root = request(route);
            String body = root.toString();
            reject("diagnosis", body);
            reject(route, body + "{}");
            reject(route, root.put("contract", 2).toString());
            reject(route, root.put("contract", 1).put("templateVersion", 99).toString());
            reject(route, body.replace("\"payload\":{", "\"payload\":{\"prompt\":\"x\","));
            reject(route, body.replace("\"id\":0", "\"id\":\"0\""));
            reject(route, body.replace("\"id\":0", "\"id\":0,\"id\":0"));
            reject(route, body.replace("\"id\":0", "\"id\":1"));
            reject(route, body.replace("\"id\":0,", ""));
            reject(route, body.replace("\"id\":0", "\"headers\":{},\"id\":0"));
            reject(route, body.replace("\"start\":0", "\"start\":1"));
            reject(route, body.replace("\"Read\"", "\"ReadX\""));
        }
        reject("core", request("core").toString().replace("s2", "s1"));
        reject("detail", request("detail").toString().replace("\"endToken\":0", "\"endToken\":99"));
        reject("chat", request("chat").toString().replace("user", "system"));
        reject("chat", request("chat").toString().replace("\"after\":\"\"", "\"after\":\"" + "a".repeat(801) + "\""));
        reject("correction", request("correction").toString().replace("这里", "a".repeat(2001)));
        reject("repair", request("repair").toString().replace("\"rawOccurrence\":1", "\"rawOccurrence\":2"));
        reject("repair", request("repair").toString().replace("\"rawOccurrence\":0", "\"rawOccurrence\":null"));
        reject("core", "[".repeat(18) + "]".repeat(18));
        reject("core", "汉".repeat(90000));
    }

    @Test void nonJsonRequiresEntirePreviousBatch() throws Exception {
        checkWholeBatch("<invalid> {{sentences}} $0");
        checkWholeBatch("{\"sentences\":[]}\n{\"other\":1}");
    }

    private void checkWholeBatch(String raw) throws Exception {
        var root = request("repair");
        var p = (tools.jackson.databind.node.ObjectNode) root.get("payload");
        p.put("raw", raw);
        var groups = p.putArray("groups");
        for (String id : new String[]{"s1", "s2", "s3"}) {
            groups.addObject().put("sentenceId", id).put("kind", "missing").putArray("errors")
                    .addObject().put("path", "").put("message", "missing");
            if (!id.equals("s3")) reject("repair", root.toString());
        }
        assertThrows(IllegalArgumentException.class,()->Job.parse(Job.Client.ADMIN,"repair",root.toString()));
        for (var client : java.util.List.of(Job.Client.CHROME,Job.Client.IDEA)) {
            assertTrue(catalog.render(Job.parse(client, "repair", root.toString())).endsWith("Invalid JSON:\n\n" + raw));
        }
        for (String unsafe : new String[]{"x".repeat(131073), "[".repeat(18) + "]".repeat(18),
                "[" + "0,".repeat(1024) + "0]", "[".repeat(600) + "]".repeat(600)}) {
            p.put("raw", unsafe);
            reject("repair", root.toString());
            p.put("raw", "{}\n" + unsafe);
            reject("repair", root.toString());
        }
    }

    @Test void missingArrayVariants() throws Exception {
        var variant = json.readTree(Files.readString(Path.of("../shared-fixtures/official-ai-v1.json"))).get("missingArrayRepair");
        var root = request(variant.get("base").asString());
        var p = (tools.jackson.databind.node.ObjectNode) root.get("payload");
        p.put("raw", variant.get("raw").asString());
        var missing = p.get("groups").valueStream().filter(g -> g.get("sentenceId").equals(variant.get("sentenceId"))).findFirst().orElseThrow();
        p.putArray("groups").add(missing);
        assertThrows(IllegalArgumentException.class,()->Job.parse(Job.Client.ADMIN,"repair",root.toString()));
        for (var client : java.util.List.of(Job.Client.CHROME,Job.Client.IDEA)) {
            var actual = catalog.render(Job.parse(client, "repair", root.toString()));
            assertTrue(actual.endsWith("Invalid JSON:\n\n" + variant.get(client.name().toLowerCase(java.util.Locale.ROOT))));
        }
        String chromeOnly = request("sentence-details").toString();
        assertThrows(IllegalArgumentException.class, () -> Job.parse(Job.Client.IDEA, "sentence-details", chromeOnly));
    }

    @Test void detailAllowsDrillingIntoSubRanges() throws Exception {
        var root = request("detail");
        var p = root.get("payload");
        ((tools.jackson.databind.node.ObjectNode) p.get("core").get("components").get(1)).put("endToken", 4);
        ((tools.jackson.databind.node.ObjectNode) p.get("focus")).put("startToken", 2).put("endToken", 2);
        assertTrue(catalog.render(Job.parse(Job.Client.CHROME, "detail", root.toString())).endsWith(p.get("focus").toString()));
        ((tools.jackson.databind.node.ObjectNode) p.get("focus")).put("endToken", 5);
        reject("detail", root.toString());
    }

    @Test void strictEnvelope() {
        for (String invalid : new String[]{"{}", "{\"contract\":1,\"templateVersion\":21,\"payload\":{\"sentences\":[]}}"}) {
            assertThrows(IllegalArgumentException.class, () -> Job.parse(Job.Client.CHROME, "core", invalid));
        }
    }
}
