package com.repoguard.agent.review;

import com.knuddels.jtokkit.Encodings;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

final class OfflinePromptMeasurement {
    private static final String MODEL = System.getProperty("replay.model", "gpt-4");
    private static final com.knuddels.jtokkit.api.Encoding ENCODER =
        Encodings.newLazyEncodingRegistry().getEncodingForModel(MODEL).orElseThrow();
    private static final BigDecimal INPUT = price("replay.inputPerMillion");
    private static final BigDecimal OUTPUT = price("replay.outputPerMillion");
    private final List<String> rows = new ArrayList<>(List.of(
        "sample,revision,mode,type,risk,correct,elapsedNs,characters,inputTokens,responseTokens,estimatedCost"));
    private final TreeMap<String, Totals> groups = new TreeMap<>();

    private static BigDecimal price(String key) {
        String raw = System.getProperty(key);
        if (raw == null) return null;
        var value = new BigDecimal(raw);
        if (value.signum() < 0 || Math.abs((long) value.scale()) > 12) throw new IllegalArgumentException(key);
        return value;
    }

    static final class Totals {
        long chars, input, output, nanos, count, correct, calls;

        void record(String system, String user, String response) {
            calls++;
            chars += system.codePointCount(0, system.length()) + user.codePointCount(0, user.length());
            input += ENCODER.countTokensOrdinary(system) + ENCODER.countTokensOrdinary(user);
            output += ENCODER.countTokensOrdinary(response);
        }

        String values() {
            return correct + "," + nanos + "," + chars + "," + input + "," + output + "," + cost(input, output);
        }
    }

    private static String cost(long input, long output) {
        return INPUT == null || OUTPUT == null ? "NA" : INPUT.multiply(BigDecimal.valueOf(input))
            .add(OUTPUT.multiply(BigDecimal.valueOf(output))).movePointLeft(6).toPlainString();
    }

    void add(String id, int revision, String mode, String type, String risk, boolean correct, Totals sample) {
        if (!id.matches("[a-zA-Z0-9_-]+") || !type.matches("[a-zA-Z0-9]+")) throw new IllegalArgumentException();
        sample.correct = correct ? 1 : 0;
        rows.add(id + "," + revision + "," + mode + "," + type + "," + risk + "," + sample.values());
        for (var key : List.of(mode + ",all,all", mode + "," + type + "," + risk)) {
            Totals sum = groups.computeIfAbsent(key, ignored -> new Totals());
            sum.count++;
            sum.calls += sample.calls;
            sum.correct += sample.correct;
            sum.chars += sample.chars;
            sum.input += sample.input;
            sum.output += sample.output;
            sum.nanos += sample.nanos;
        }
    }

    void write() throws IOException {
        Path dir = Files.createDirectories(Path.of("target", "optimization-acceptance"));
        Files.write(dir.resolve("prompt-pairs.csv"), rows);
        var summary = new ArrayList<String>();
        summary.add("model,mode,type,risk,samples,correct,elapsedNs,characters,inputTokens,responseTokens,estimatedCost");
        groups.forEach((key, sum) -> summary.add(MODEL + "," + key + "," + sum.count + "," + sum.values()));
        Files.write(dir.resolve("prompt-summary.csv"), summary);
        summary.forEach(row -> System.out.println("PROMPT_MEASURE " + row));
        var savings = new ArrayList<String>();
        savings.add("model,mode,samples,calls,savedCalls,savedInputTokens,savedResponseTokens,estimatedSavings");
        Totals full = groups.get("full,all,all");
        for (String mode : List.of("full", "incremental", "concise", "combined")) {
            Totals result = groups.get(mode + ",all,all");
            long input = full.input - result.input;
            long output = full.output - result.output;
            if (result.count != full.count || result.correct != full.correct || output < 0
                || (!mode.equals("full") && input <= 0)) {
                throw new AssertionError("invalid comparison for " + mode);
            }
            savings.add(MODEL + "," + mode + "," + result.count + "," + result.calls + ","
                + (full.calls - result.calls) + "," + input + "," + output + "," + cost(input, output));
        }
        Files.write(dir.resolve("prompt-savings.csv"), savings);
    }
}
