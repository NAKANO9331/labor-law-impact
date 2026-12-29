package tw.lawflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.*;
import tools.jackson.databind.JsonNode;

/** 真實 PostgreSQL、真實 HTTP、真實修法；只有 Agent 是替身，且假設它不可信。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FlowTest {
    static final String PASSWORD = UUID.randomUUID().toString();
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final HttpServer AGENT;
    static volatile Function<JsonNode, Object> behaviour;
    static volatile int calls;

    static {
        try {
            AGENT = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            AGENT.createContext("/assessments", ex -> {
                calls++;
                Object r = behaviour.apply(Fixtures.JSON.readTree(ex.getRequestBody().readAllBytes()));
                byte[] out = r == null ? new byte[0] : Fixtures.JSON.writeValueAsBytes(r);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(r == null ? 503 : 200, out.length == 0 ? -1 : out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            AGENT.start();
        } catch (IOException e) { throw new IllegalStateException(e); }
    }

    @DynamicPropertySource static void p(DynamicPropertyRegistry r) throws IOException {
        var pg = EmbeddedPostgres.start();
        r.add("spring.datasource.url", () -> pg.getJdbcUrl("postgres", "postgres"));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("lawflow.user-password", () -> PASSWORD);
        r.add("lawflow.job.poll-interval", () -> "50ms");
        r.add("lawflow.job.retry-delay", () -> "30ms");
        r.add("lawflow.agent.url", () -> "http://localhost:" + AGENT.getAddress().getPort());
        r.add("lawflow.agent.secret", () -> "s".repeat(40));
    }
    @Value("${local.server.port}") int port;
    @Autowired JdbcClient db;
    record Reply(int status, JsonNode body, byte[] raw) {}

    @BeforeEach void clean() { // audit_log 不可刪，其餘清空
        db.sql("truncate law_version, amendment, law_change, rulebook, rulebook_version, rule_article, assessment, impact_item, job, run, agent_tool_call restart identity cascade").update();
        calls = 0;
        behaviour = r -> Map.of("triage", Map.of(), "drafts", List.of());
    }

    Reply send(String user, String method, String path, byte[] body, String type) {
        try {
            var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", type).header("Accept", "application/json, text/event-stream, */*")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            if (user != null) b.header("Authorization", user.startsWith("Bearer") ? user : "Basic " + Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes()));
            var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            boolean json = r.headers().firstValue("content-type").orElse("").contains("json");
            return new Reply(r.statusCode(), json && r.body().length > 0 ? Fixtures.JSON.readTree(r.body()) : null, r.body());
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    Reply call(String user, String method, String path, Object body) { return send(user, method, "/api" + path, body == null ? null : Fixtures.JSON.writeValueAsBytes(body), "application/json"); }
    Reply upload(String path, byte[] file, Map<String, String> fields) {
        var out = new ByteArrayOutputStream();
        fields.forEach((k, v) -> out.writeBytes(("--b\r\nContent-Disposition: form-data; name=\"" + k + "\"\r\n\r\n" + v + "\r\n").getBytes(StandardCharsets.UTF_8)));
        out.writeBytes("--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"f\"\r\n\r\n".getBytes());
        out.writeBytes(file);
        out.writeBytes("\r\n--b--\r\n".getBytes());
        return send("legal", "POST", "/api" + path, out.toByteArray(), "multipart/form-data; boundary=b");
    }
    String amend(String before, String after) {
        assertThat(upload("/laws", Fixtures.bytes(before), Map.of()).body().get("outcome").asString()).isEqualTo("BASELINE");
        return upload("/laws", Fixtures.bytes(after), Map.of()).body().get("amendmentId").asString();
    }
    String rulebook() {
        try { return upload("/rulebooks", Files.readAllBytes(Path.of("samples/work-rules-sample.txt")), Map.of("name", "工作規則", "effectiveOn", "2026-01-01")).body().get("rulebookId").asString(); } catch (IOException e) { throw new IllegalStateException(e); }
    }
    JsonNode assess(String amendment, String rulebook) {
        String id = call("legal", "POST", "/assessments", Map.of("amendmentId", amendment, "rulebookId", rulebook)).body().get("id").asString();
        for (long end = System.currentTimeMillis() + 15000; System.currentTimeMillis() < end; ) {
            var v = call("legal", "GET", "/assessments/" + id, null).body();
            if (!v.get("status").asString().equals("RUNNING")) return v;
            try { Thread.sleep(30); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }
        throw new AssertionError("逾時");
    }
    static JsonNode item(JsonNode v, String rule) { return v.get("items").valueStream().filter(i -> rule == null ? i.get("ruleNo").isNull() : rule.equals(i.get("ruleNo").asString(""))).findFirst().orElseThrow(() -> new AssertionError(rule + " " + v.get("items"))); }
    Reply decide(JsonNode v, JsonNode i, Map<String, Object> d) { return call("legal", "POST", "/assessments/" + v.get("id").asString() + "/items/" + i.get("id").asLong(), d); }
    static final String NEW7 = "員工本人結婚者給予婚假十四日，工資照給，應於結婚登記日前十日起三個月內請畢。";
    static Map<String, Object> marriage() { return Map.of("triage", Map.of("C1", List.of("7"), "C2", List.of()), "drafts", List.of(Map.of("ruleNo", "7", "changeNos", List.of("C1"), "issue", "BELOW_STANDARD", "quote", "給予婚假八日", "proposedText", NEW7))); }

    @Test void marriageLeaveFromLawToPublishedRule() throws IOException {
        behaviour = r -> marriage();
        String book = rulebook();
        var v = assess(amend("leave-before", "leave-after"), book);
        var i = item(v, "7");
        assertThat(i.get("source").asString()).isEqualTo("BOTH");
        assertThat(i.at("/timing/code").asString()).isEqualTo("NOW"); // 2026-10-01 已施行
        String base = "/assessments/" + v.get("id").asString();
        assertThat(call("approver", "POST", base + "/publish", null).status()).isEqualTo(409); // 尚未審閱
        assertThat(decide(v, i, Map.of("accept", true, "text", NEW7)).status()).isEqualTo(200);
        assertThat(call("legal", "POST", base + "/publish", null).status()).isEqualTo(403);
        assertThat(call("approver", "POST", base + "/publish", null).body().get("status").asString()).isEqualTo("PUBLISHED");
        assertThat(call("legal", "GET", "/rulebooks/" + book, null).body().toString()).contains("婚假十四日").contains("喪假八日");
        var doc = send("legal", "GET", "/api" + base + "/comparison.docx", null, "application/json");
        try (var d = new XWPFDocument(new ByteArrayInputStream(doc.raw()))) {
            var row = d.getTables().getFirst().getRow(1);
            assertThat(row.getCell(0).getText()).contains("婚假十四日");
            assertThat(row.getCell(1).getText()).contains("婚假八日");
            assertThat(row.getCell(2).getText()).contains("勞工請假規則", "2026-10-01");
        }
    }

    @Test void pendingLawCanBePreparedButNotPublished() {
        String text = "女性員工分娩前後，停止工作，給予產假十四星期；妊娠三個月以上流產者，給予產假四星期。";
        behaviour = r -> Map.of("triage", Map.of("C3", List.of("11")), "drafts", List.of(Map.of("ruleNo", "11", "changeNos", List.of("C3"), "issue", "BELOW_STANDARD", "quote", "給予產假8週", "proposedText", text)));
        var v = assess(amend("gender-before", "gender-after"), rulebook());
        assertThat(item(v, "11").at("/timing/code").asString()).isEqualTo("PREPARE");
        assertThat(v.get("notices").toString()).contains("沒有評估到 C1、C2、C4");
        for (var i : v.get("items")) decide(v, i, i.get("ruleNo").asString("").equals("11") ? Map.of("accept", true, "text", text) : Map.of("accept", false, "reason", "不影響"));
        var r = call("approver", "POST", "/assessments/" + v.get("id").asString() + "/publish", null);
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.body().get("detail").asString()).contains("施行日尚未確定");
    }

    @Test void laterAnnouncedDateUpdatesTheSameAmendment() {
        String a = amend("osh-before", "osh-pending");
        assertThat(call("legal", "GET", "/amendments/" + a, null).body().get(0).at("/effective/status").asString()).isEqualTo("PENDING");
        var r = upload("/laws", Fixtures.bytes("osh-dated"), Map.of()).body();
        assertThat(r.get("amendmentId").asString()).isEqualTo(a);
        assertThat(call("legal", "GET", "/amendments/" + a, null).body().get(0).at("/effective/on").asString()).isEqualTo("2026-07-01");
        assertThat(upload("/laws", Fixtures.bytes("osh-before"), Map.of()).status()).isEqualTo(409); // 不能倒著匯入
        assertThat(upload("/laws", Fixtures.bytes("osh-dated"), Map.of()).body().get("outcome").asString()).isEqualTo("UNCHANGED");
    }

    @Test void untrustedDraftBecomesManualItemAndScannerIsNeverSilenced() {
        behaviour = r -> Map.of("triage", Map.of("C1", List.of(), "C2", List.of()), "missing", List.of("C2"),
                "drafts", List.of(Map.of("ruleNo", "7", "changeNos", List.of("C1"), "issue", "NO_IMPACT", "note", "沒有影響"), Map.of("ruleNo", "8", "changeNos", List.of("C1"), "issue", "BELOW_STANDARD", "quote", "喪假八日", "proposedText", "喪假三十五日")));
        var v = assess(amend("leave-before", "leave-after"), rulebook());
        assertThat(item(v, "7").get("note").asString()).contains("規則寫 8，新標準是 [14]"); // 模型說沒事，但天數由程式比過，不會消失
        assertThat(item(v, "8").get("proposedText").isNull()).isTrue();
        assertThat(item(v, "8").get("note").asString()).contains("35日");
        assertThat(v.get("notices").toString()).contains("缺少 C2 的對應條文");
    }

    /** 「不需要新增」不再提醒；「與這次無關的疑慮」只列為提醒，不進入要修改的清單。 */
    @Test void outOfScopeConcernIsANoticeNotAnItem() {
        behaviour = r -> Map.of("triage", Map.of("C1", List.of("7", "4"), "C2", List.of()), "missing", List.of("C1"), "drafts", List.of(((List<?>) marriage().get("drafts")).getFirst(),
                Map.of("changeNos", List.of("C1"), "issue", "NO_IMPACT", "note", "第七條已處理"), Map.of("ruleNo", "4", "changeNos", List.of("C1"), "issue", "OUT_OF_SCOPE", "note", "全勤獎金的扣發條件可能過嚴")));
        var v = assess(amend("leave-before", "leave-after"), rulebook());
        assertThat(v.get("items").valueStream().map(i -> i.get("ruleNo").asString())).containsExactly("7");
        assertThat(v.get("notices").toString()).contains("全勤獎金").doesNotContain("缺少");
    }

    /** 全新的法條只要和工作規則有關，就不能沒有結論：沒交代要提醒，說不需要也要讓人看到理由。 */
    @Test void brandNewArticleNeverDisappearsSilently() {
        String no = CheckerTest.GENDER.changes().stream().filter(c -> c.articleNo().equals("16-1")).findFirst().orElseThrow().no();
        String a = amend("gender-before", "gender-after"), book = rulebook();
        behaviour = r -> Map.of("triage", Map.of(no, List.of("14")), "drafts", List.of(Map.of("ruleNo", "14", "changeNos", List.of(no), "issue", "NO_IMPACT", "note", "另立一條")));
        var first = assess(a, book);
        // 沒有人提出育兒假時，程式依新條文寫出基本版本，不會只留一句提醒
        assertThat(item(first, null).get("source").asString()).isEqualTo("RULE");
        assertThat(item(first, null).get("proposedText").asString()).contains("育兒假", "六十日");
        assertThat(call("legal", "POST", "/assessments/" + first.get("id").asString() + "/cancel", null).status()).isLessThan(300);
        behaviour = r -> Map.of("triage", Map.of(no, List.of("14")), "drafts", List.of(Map.of("changeNos", List.of(no), "issue", "NO_IMPACT", "note", "第十四條已寫明")));
        assertThat(assess(a, book).get("notices").toString()).contains("第 16-1 條（第十四條已寫明）").doesNotContain("缺少");
    }

    @Test void agentOutageFallsBackToScanner() {
        behaviour = r -> null;
        var v = assess(amend("leave-before", "leave-after"), rulebook());
        assertThat(calls).isEqualTo(3);
        assertThat(v.get("engine").asString()).isEqualTo("RULES");
        assertThat(item(v, "7").get("source").asString()).isEqualTo("RULE");
        assertThat(item(v, "7").get("proposedText").asString()).contains("婚假十四日"); // 沒有模型時，法條明列的天數仍由程式改好
        assertThat(v.get("notices").toString()).contains("可能遺漏");
    }

    @Test void newArticleIsInsertedInOrderAndStaleBaseIsRejected() {
        String article = "員工為親自照顧八歲以下子女，得依法請育兒假。";
        behaviour = r -> Map.of("triage", Map.of("C1", List.of("7"), "C2", List.of()), "drafts", List.of(((List<?>) marriage().get("drafts")).getFirst(), Map.of("changeNos", List.of("C1"), "issue", "MISSING", "proposedText", "員工請婚假得分次請休。", "basis", "給予婚假十四日")));
        String book = rulebook(), a = amend("leave-before", "leave-after");
        var v = assess(a, book);
        assertThat(call("legal", "POST", "/assessments", Map.of("amendmentId", a, "rulebookId", book)).status()).isEqualTo(409); // 進行中的不能重複
        assertThat(decide(v, item(v, null), Map.of("accept", true, "text", article)).status()).isEqualTo(422);
        assertThat(decide(v, item(v, null), Map.of("accept", true, "text", article, "articleNo", "8")).status()).isEqualTo(422);
        assertThat(decide(v, item(v, null), Map.of("accept", true, "text", article, "articleNo", "7-1")).status()).isEqualTo(200);
        decide(v, item(v, "7"), Map.of("accept", true, "text", NEW7));
        assertThat(call("approver", "POST", "/assessments/" + v.get("id").asString() + "/publish", null).status()).isEqualTo(200);
        var nos = call("legal", "GET", "/rulebooks/" + book, null).body().valueStream().map(x -> x.get("no").asString()).toList();
        assertThat(nos).containsSequence("7", "7-1", "8");
    }

    @Test void mcpIsScopedToTheRunAndReadOnly() {
        var seen = new HashMap<String, String>();
        behaviour = r -> {
            String t = "Bearer " + r.get("token").asString();
            Function<Map<String, Object>, String> rpc = b -> { var x = new HashMap<>(b); x.put("jsonrpc", "2.0"); x.put("id", 1); return new String(send(t, "POST", "/mcp", Fixtures.JSON.writeValueAsBytes(x), "application/json").raw(), StandardCharsets.UTF_8); };
            seen.put("tools", rpc.apply(Map.of("method", "tools/list", "params", Map.of())));
            seen.put("rules", rpc.apply(Map.of("method", "tools/call", "params", Map.of("name", "get_rules", "arguments", Map.of("nos", List.of("7"))))));
            seen.put("api", String.valueOf(send(t, "GET", "/api/assessments", null, "application/json").status()));
            seen.put("token", t);
            return marriage();
        };
        assess(amend("leave-before", "leave-after"), rulebook());
        assertThat(seen.get("tools")).contains("get_overview", "get_rules", "search_rules", "check_draft").doesNotContain("publish");
        assertThat(seen.get("rules")).contains("婚假八日").doesNotContain("喪假八日");
        assertThat(seen.get("api")).isEqualTo("401");
        assertThat(send(seen.get("token"), "POST", "/mcp", "{}".getBytes(), "application/json").status()).isEqualTo(401); // 用完即失效
    }
}
