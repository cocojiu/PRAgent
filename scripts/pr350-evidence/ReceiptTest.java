package com.repoguard.agent.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;

public final class ReceiptTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static void check(String text, String reason, String expected, boolean pass) throws Exception {
        var receipt = JSON.createObjectNode();
        Pr345Job.diagnose(JSON, receipt, text, reason);
        if (!expected.equals(receipt.path("reply_status").asText())
            || pass != receipt.path("line_check_passed").asBoolean() || receipt.toString().contains("private"))
            throw new AssertionError(receipt);
    }
    public static void main(String[] args) throws Exception {
        String hit = "{\"findings\":[{\"filePath\":\"repoguard-backend/.mvn/wrapper/maven-wrapper.properties\",\"lineNumber\":3}]}";
        check(hit, "stop", "line_match", true);
        check(hit, "length", "line_match", false);
        check(hit, "private", "line_match", false);
        check(hit.replace(":3", ":3.5"), "stop", "line_miss", false);
        check("{\"findings\":[{\"title\":\"private", "length", "incomplete_json", false);
        check("{\"findings\":[]}", "stop", "line_miss", false);
        check("{}", "stop", "invalid_schema", false);
        check("", "", "empty", false);
        check(hit + " {}", "stop", "invalid_json", false);
        if (args.length == 1) {
            byte[] original = Files.readAllBytes(Path.of(args[0]));
            var expected = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(original);
            expected.put("max_completion_tokens", 4096);
            if (!expected.equals(JSON.readTree(Pr345Job.prepare(original)))) throw new AssertionError();
            original[0] ^= 1;
            try { Pr345Job.prepare(original); throw new AssertionError(); }
            catch (IllegalArgumentException ok) { /* reject modified input */ }
        }
        System.out.println("Receipt tests passed");
    }
}
