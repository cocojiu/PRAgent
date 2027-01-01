package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.repoguard.agent.config.LlmReviewContextProperties;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LlmSourceContextSlicerTest {
    @Test
    void narrowsOrdinaryMethodsAndProseButKeepsSensitiveAndMultiHunkContext() {
        var slicer = new LlmSourceContextSlicer(new LlmReviewContextProperties());
        String path = "src/Formatter.java";
        String text = "class Formatter {\n" + "    private int value;\n".repeat(45)
            + "    @Override\n    public String format() {\n        return display();\n    }\n"
            + "    private int other;\n".repeat(45) + "}";
        var file = new PullRequestChangedFile(path, "modified", 1, 0, "@@ -49 +49 @@\n+        return display();",
            ChangedFileContext.available(path, "head", text));
        var focus = slicer.slice(file, 4);
        assertThat(focus.numberedContent()).contains("L47:     @Override", "L48:     public", "L49:", "L50:")
            .doesNotContain("L80:");
        assertThat(focus.symbols()).contains("Formatter");
        assertThat(slicer.slice(file, 1).numberedContent()).contains("L80:");
        var multi = new PullRequestChangedFile(path, "modified", 2, 0, file.patch() + "\n@@ -80 +80 @@\n+other",
            file.context());
        assertThat(slicer.slice(multi, 4).numberedContent()).contains("L1:", "L80:");
        var doc = new PullRequestChangedFile("guide.md", "modified", 1, 0, "@@ -45 +45 @@\n+new",
            ChangedFileContext.available("guide.md", "head", "text here\n".repeat(100)));
        assertThat(slicer.slice(doc, 4).numberedContent()).contains("L45:").doesNotContain("L1:", "L90:");
        var context = new LlmReviewContextBuilder().build(new PullRequestDiff("team", "demo", 1, List.of(file, file)));
        assertThat(context.slices()).hasSize(1);
    }


    @Test
    void selectsCompleteChangedMethodWithStableLineNumbers() {
        List<String> lines = new ArrayList<>();
        lines.add("public class HugeService {");
        for (int line = 2; line < 81; line++) {
            lines.add("    private int field" + line + ";");
        }
        lines.add("    public void changed() {");
        lines.add("        before();");
        lines.add("        dangerous();");
        lines.add("        after();");
        lines.add("    }");
        for (int line = 86; line <= 140; line++) {
            lines.add("    private int tail" + line + ";");
        }
        lines.add("}");
        String path = "src/main/java/com/example/HugeService.java";
        PullRequestChangedFile file = new PullRequestChangedFile(
            path,
            "modified",
            1,
            0,
            """
                @@ -81,3 +81,4 @@ public void changed() {
                     public void changed() {
                +        dangerous();
                     }
                """,
            ChangedFileContext.available(path, "head-a", String.join("\n", lines))
        );
        LlmReviewContextProperties properties = new LlmReviewContextProperties();
        properties.setMaxSliceChars(512);

        LlmContextSlice slice = new LlmSourceContextSlicer(properties).slice(file, 1);

        assertThat(slice).isNotNull();
        assertThat(slice.startLine()).isEqualTo(81);
        assertThat(slice.endLine()).isEqualTo(85);
        assertThat(slice.numberedContent()).contains(
            "L81:     public void changed() {",
            "L83:         dangerous();",
            "L85:     }"
        );
        assertThat(slice.symbols()).contains("HugeService");
        assertThat(slice.role()).isEqualTo(LlmContextSlice.Role.SOURCE);
    }
}
