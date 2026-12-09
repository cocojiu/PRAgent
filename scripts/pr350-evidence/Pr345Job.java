package com.repoguard.agent.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.repoguard.agent.external.*;
import com.repoguard.agent.mapper.ReviewPolicyConfigMapper;
import com.repoguard.agent.security.SecretCryptoService;
import com.repoguard.agent.tenancy.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.web.client.RestClient;

public final class Pr345Job {
    static final BigDecimal COST_CAP = new BigDecimal("0.11");
    static final String ORIGINAL_HASH = "a9ef6f996e592eb334e0ee45a5f8cf56c0459137b7ea849ac925da427446216e";
    static final String HASH = "470f56e2ba48eed4c9a2158a8cf4498f9c89028174a8496b630c231ab329b370";
    static final String CALL_ID = "pr345-generation-" + HASH;
    static String secret(String name) throws Exception {
        return Files.readString(Path.of("/run/secrets", name)).strip();
    }
    public static void main(String[] args) {
        try { run(args); }
        catch (Exception | LinkageError failure) {
            System.err.println("JOB_FAILED " + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }
    static byte[] prepare(byte[] original) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        if (!ORIGINAL_HASH.equals(HexFormat.of().formatHex(sha.digest(original)))) throw new IllegalArgumentException();
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        byte[] body = new String(original, utf8).replace("\"max_completion_tokens\":1024", "\"max_completion_tokens\":4096").getBytes(utf8);
        if(!HASH.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)))) throw new IllegalArgumentException();
        return body;
    }
    static void run(String[] args) throws Exception {
        if(args.length!=2 || !Set.of("inspect","send").contains(args[0])) throw new IllegalArgumentException();
        byte[] body=prepare(Files.readAllBytes(Path.of(args[1])));
        var json=new ObjectMapper();
        var tree=json.readTree(body);
        var data=json.readValue(body,new TypeReference<LinkedHashMap<String,Object>>(){});
        var source=new DriverManagerDataSource(System.getenv("SPRING_DATASOURCE_URL"),System.getenv("SPRING_DATASOURCE_USERNAME"),secret("spring.datasource.password"));
        var db=new JdbcTemplate(source);
        long tenant=db.queryForObject("select tenant_id from review_task where id=109880 and organization='cocojiu' and repository='PRAgent' and pr_number=345 and commit_sha='a61ee8b32e17da41e290f722746757bf48d43762'",Long.class);
        var config=new Configuration(new org.apache.ibatis.mapping.Environment("job",new JdbcTransactionFactory(),source));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ReviewPolicyConfigMapper.class);
        var env=new StandardEnvironment();env.setActiveProfiles("prod");
        var metrics=new SimpleMeterRegistry();
        try(var scope=TenantContext.withTenant(tenant);var session=new SqlSessionFactoryBuilder().build(config).openSession()){
            var crypto=new SecretCryptoService(secret("repoguard.security.encryption-key"),System.getenv("REPOGUARD_SECURITY_ENCRYPTION_KEY_ID"),secret("repoguard.security.encryption-salt"),false,metrics,env);
            var settings=new ReviewPolicyProvider(session.getMapper(ReviewPolicyConfigMapper.class),crypto).getSettings();
            if(!settings.readyForLlmReview() || !"qwen3.7-plus".equals(settings.modelName()) || !"https://dashscope.aliyuncs.com/compatible-mode/v1".equals(settings.baseUrl())) throw new IllegalStateException("policy");
            int prior=db.queryForObject("select count(*) from llm_usage_call where tenant_id=? and call_key=?",Integer.class,tenant,CALL_ID);
            if(prior!=0) throw new IllegalStateException("already claimed");
            System.out.println("POLICY_AND_DIGEST_MATCH");
            var inputPrice = settings.conservativeInputTokenPricePerMillion();
            var outputPrice = settings.outputTokenPricePerMillion();
            if (inputPrice == null || outputPrice == null || inputPrice.signum() <= 0 || outputPrice.signum() <= 0)
                throw new IllegalStateException("unknown price");
            var required = inputPrice.multiply(BigDecimal.valueOf(35667)).add(outputPrice.multiply(BigDecimal.valueOf(4106))).movePointLeft(6);
            System.out.println("prior_calls=0 evaluation_reservation_tokens=39773 estimated_cost_upper_bound=" + required.toPlainString());
            if (required.compareTo(COST_CAP) > 0) throw new IllegalStateException("cost cap");
            if(args[0].equals("inspect")) return;
            var ledger=new LlmUsageBudgetLedger(db,new DataSourceTransactionManager(source),json,new TenantProperties(),metrics,BigDecimal.ZERO);
            var extractor=new LlmChatCompletionResponseExtractor(json);
            var sent=new java.util.concurrent.atomic.AtomicBoolean();
            var client=RestClient.builder().requestInterceptor((req,wire,execution)->{
                if(!req.getURI().toString().equals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions")
                    || !json.readTree(wire).equals(tree) || !sent.compareAndSet(false,true)) throw new IllegalStateException("request mismatch");
                req.getHeaders().setContentLength(body.length);
                return execution.execute(req,body);
            });
            var transport=new LlmChatTransport(client,new ExternalHttpJsonResponseReader(json,new ExternalHttpResponseReader()),extractor,ledger);
            var result=transport.execute(new LlmEvaluationBudget(39773,COST_CAP),settings,tree.at("/messages/0/content").asText(),tree.at("/messages/1/content").asText(),4096,data,new LlmProviderCapability("dashscope",LlmStructuredOutputMode.JSON_SCHEMA),null,CALL_ID,"chat_completions");
            if(!"SETTLED".equals(db.queryForObject("select status from llm_usage_call where tenant_id=? and call_key=?",String.class,tenant,CALL_ID))) throw new IllegalStateException("unsettled");
            var reply = result.at("/choices/0/message/content").asText();
            System.out.println(json.writeValueAsString(Map.of("content", reply))); // Private host receipt
            var receipt = json.createObjectNode();
            receipt.put("stage", "generation");
            receipt.put("ledger", "SETTLED");
            receipt.put("request_sha256", HASH);
            receipt.put("model", "qwen3.7-plus");
            receipt.put("prompt_tokens", result.at("/usage/prompt_tokens").asLong(-1));
            receipt.put("completion_tokens", result.at("/usage/completion_tokens").asLong(-1));
            diagnose(json, receipt, reply, result.at("/choices/0/finish_reason").asText(""));
            System.out.println(json.writeValueAsString(receipt));
        }
    }

    static void diagnose(ObjectMapper json, com.fasterxml.jackson.databind.node.ObjectNode receipt,
                         String reply, String reason) throws Exception {
        String finish = switch (reason) {
            case "stop", "length", "content_filter", "tool_calls" -> reason;
            case "" -> "missing";
            default -> "other";
        };
        receipt.put("finish_reason", finish);
        receipt.put("findings_array", false);
        receipt.put("reported_expected_line", false);
        String status;
        try {
            var root = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(reply);
            var findings = root == null ? null : root.path("findings");
            boolean array = findings != null && findings.isArray();
            receipt.put("findings_array", array);
            boolean hit = false;
            if (array) {
                for (var f : findings) {
                    var line = f.path("lineNumber");
                    hit |= "repoguard-backend/.mvn/wrapper/maven-wrapper.properties".equals(f.path("filePath").asText())
                        && line.isIntegralNumber() && line.canConvertToInt() && line.intValue() == 3;
                }
            }
            receipt.put("reported_expected_line", hit);
            status = reply.isBlank() ? "empty" : !array ? "invalid_schema" : hit ? "line_match" : "line_miss";
        } catch (com.fasterxml.jackson.core.io.JsonEOFException eof) {
            status = "incomplete_json";
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            status = "invalid_json";
        }
        receipt.put("reply_status", status);
        receipt.put("line_check_passed", finish.equals("stop") && status.equals("line_match"));
    }
}
