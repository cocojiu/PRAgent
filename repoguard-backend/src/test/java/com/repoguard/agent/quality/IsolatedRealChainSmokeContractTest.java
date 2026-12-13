package com.repoguard.agent.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class IsolatedRealChainSmokeContractTest {

    @Test
    void smokeComposeAndWorkflowsAreValidYamlDocuments() throws IOException {
        Yaml yaml = new Yaml();

        assertInstanceOf(Map.class, yaml.load(read("docker-compose.smoke.yml")));
        assertInstanceOf(Map.class, yaml.load(read(".github/workflows/release-images.yml")));
        assertInstanceOf(Map.class, yaml.load(read(".github/workflows/real-chain-smoke.yml")));
    }

    @Test
    void smokeComposeKeepsInfrastructurePrivateAndProjectScoped() throws IOException {
        String compose = read("docker-compose.smoke.yml");

        assertThat(compose)
            .doesNotContain("container_name:")
            .doesNotContain("repoguard_mysql_data")
            .doesNotContain("repoguard_rabbitmq_data")
            .doesNotContain("3306:3306")
            .doesNotContain("5672:5672")
            .doesNotContain("15672:15672")
            .doesNotContain("REPOGUARD_OUTBOUND_LLM_ALLOWED_HOSTS: ${")
            .contains("REPOGUARD_OUTBOUND_LLM_ALLOWED_HOSTS: dashscope.aliyuncs.com,api.openai.com,token-plan-cn.xiaomimimo.com")
            .contains("SMOKE_MYSQL_INNODB_BUFFER_POOL_SIZE:-160M")
            .contains("SMOKE_MYSQL_MEM_LIMIT:-416m")
            .contains("SMOKE_RABBITMQ_MEM_LIMIT:-160m")
            .contains("SMOKE_BACKEND_MEM_LIMIT:-448m")
            .contains("SMOKE_MYSQL_CPU_SHARES")
            .contains("SMOKE_RABBITMQ_CPU_SHARES")
            .contains("SMOKE_BACKEND_CPU_SHARES")
            .contains("127.0.0.1:${SMOKE_BACKEND_PORT}:8081");
    }

    @Test
    void lifecycleRunnerTargetsOnlyTheUniqueComposeProject() throws IOException {
        String lifecycle = read("performance/remote/run-isolated-real-chain-smoke.sh");
        String taskRunner = read("performance/remote/run-real-chain-smoke.sh");

        assertThat(lifecycle)
            .contains("repoguard-smoke-${run_id}-${run_attempt}")
            .contains("compose down --volumes --remove-orphans")
            .contains("trap cleanup EXIT")
            .contains("trap 'exit 130' INT TERM")
            .contains("--where=\"id = 1\"")
            .contains("--no-tablespaces")
            .contains("review_policy_config")
            .contains("SMOKE_WORKER_ENABLED=false")
            .contains("SMOKE_WORKER_ENABLED=true")
            .contains("smoke_stale_tasks_neutralized")
            .doesNotContain("docker system prune")
            .doesNotContain("repoguard-mysql")
            .doesNotContain("repoguard-backend");
        assertThat(taskRunner)
            .contains("mysql_container=\"${2:-}\"")
            .contains("compose_project=\"${3:-}\"")
            .doesNotContain("docker exec repoguard-mysql")
            .doesNotContain("docker exec repoguard-backend");
    }

    @Test
    void workflowsPublishAndInvokeCurrentIsolatedAssets() throws IOException {
        String release = read(".github/workflows/release-images.yml");
        String smoke = read(".github/workflows/real-chain-smoke.yml");

        assertThat(read("performance/remote/run-isolated-real-chain-smoke.sh"))
            .contains("smoke_min_available_memory_kib=1200000").containsPattern("(?m)^wait_for_memory\\s+stack_started=1");
        assertThat(release)
            .contains("docker-compose.smoke.yml")
            .contains("performance/remote/run-isolated-real-chain-smoke.sh")
            .contains("performance/remote/run-real-chain-smoke.sh")
            .contains("chmod 0700");
        assertThat(smoke)
            .contains("inputs.backend_image")
            .contains("inputs.backend_image_tag")
            .contains("inputs.expected_revision")
            .contains("inputs.risk_sample_pr_number")
            .contains("inputs.risk_sample_commit")
            .contains("inputs.risk_sample_branch")
            .contains("expected_risk_sample_identity")
            .contains("Risk sample must match the configured immutable closed PR head.")
            .contains("ALIYUN_DEPLOY_REGISTRY")
            .contains("docker pull")
            .contains("org.opencontainers.image.revision")
            .contains("expected_revision is required with backend_image_tag")
            .contains("read_production_secret")
            .contains("${secret_name}_FILE")
            .contains("read_production_secret REPOGUARD_SECURITY_ENCRYPTION_KEY")
            .contains("read_production_secret REPOGUARD_SECURITY_ENCRYPTION_SALT")
            .contains("read_production_secret MYSQL_PASSWORD")
            .contains("PRODUCTION_MYSQL_CONTAINER")
            .contains("PRODUCTION_MYSQL_ENV_FILE")
            .contains("exec --help | grep -q -- '--env-file'")
            .contains("exec \"${REAL_DOCKER_BIN}\" exec")
            .contains("exec \"${REAL_BASH_BIN}\" \"$@\"")
            .contains("cleanup_runtime_compatibility")
            .contains("diagnose_isolated_stack")
            .contains("smoke_remote_diagnostics=from_captured_output")
            .contains("diagnose_isolated_stack() {")
            .contains("SMOKE_TASK_RUNNER")
            .contains("SMOKE_SMALL_SPEC")
            .contains("SMOKE_MEDIUM_SPEC")
            .contains("SMOKE_RISK_SPEC")
            .contains("c8bcd39760bf8ce75128873b61acf7793fe0b372")
            .doesNotContain("3393f487dcec9cb914e5fbe9be0364dd54ea4c78")
            .contains("smoke_finding=")
            .contains("smoke_observe_violations=")
            .contains("f.feedback_status_norm")
            .doesNotContain("f.message")
            .doesNotContain("f.file_path")
            .contains("REPOGUARD_GITHUB_WEBHOOK_SECRET=\"$(openssl rand -hex 32)\"")
            .contains("smoke_backend_revision=")
            .contains("smoke_strategy_policy=")
            .contains("last_strategy_policy=\"${strategy_policy}\"")
            .contains("if [ \"${strategy_policy}\" = \"${expected_policy}\" ]; then")
            .doesNotContain("Active review strategy is not the expected OBSERVE baseline.")
            .contains("review-prompt-v5|review-context-v2|review-schema-v2|finding-verifier-v2|server-risk-v2|OBSERVE|1|1")
            .contains("SMOKE_SUMMARY_PATH: ${{ runner.temp }}/real-chain-smoke-summary.txt")
            .contains("write_observe_summary")
            .contains("smoke_exit_status=")
            .contains("policy_probe_exit_status=")
            .contains("smoke_output_log")
            .contains("actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9")
            .contains("real-chain-observe-${{ github.run_id }}-${{ github.run_attempt }}")
            .contains("if-no-files-found: warn")
            .contains("github.run_id")
            .contains("github.run_attempt")
            .contains("run-isolated-real-chain-smoke.sh")
            .contains("Verify production health after isolated smoke");
    }

    @Test
    void documentationAndReleaseBuildStayOnTheEnforcedBackendToolchain() throws IOException {
        String readme = read("README.md");
        String quality = read(".github/workflows/pr-quality.yml");
        String release = read(".github/workflows/release-images.yml");
        String wrapper = read("repoguard-backend/.mvn/wrapper/maven-wrapper.properties");
        String pom = read("repoguard-backend/pom.xml");
        String readiness = read("scripts/production-readiness-check.ps1");

        assertThat(readme)
            .contains("- Java 25")
            .contains("- JDK：25")
            .contains("- Maven：3.9.9+（低于 4.0.0）；无需全局安装，仓库内 Wrapper 固定使用 3.10.2")
            .doesNotContain("Java 26")
            .doesNotContain("JDK：26");
        assertThat(release)
            .contains("java-version: \"25\"")
            .contains("name: Build backend after PR quality")
            .contains("github.ref == 'refs/heads/PRAgent-test'")
            .contains("run: ./mvnw -B -DskipTests package")
            .contains("name: Verify and build backend")
            .contains("run: ./mvnw -B verify")
            .contains("name: Build frontend after PR quality")
            .contains("name: Verify and build frontend")
            .doesNotContain("run: mvn -B package");
        assertThat(quality)
            .contains("name: Run backend production readiness slice")
            .contains("run: ./scripts/production-readiness-check.ps1 -Mode quick")
            .contains("run: ./mvnw -B verify")
            .contains("run: ./mvnw -B -Dtest=ProductionRuntimeContextIntegrationTest,PreflightPreviewMysqlIntegrationTest,PreflightTransportIntegrationTest,ReviewMemberAssignmentMysqlIntegrationTest test")
            .contains("'integration.ReviewMemberAssignmentMysqlIntegrationTest' = 7")
            .contains("[int]$suite.skipped -ne 0")
            .doesNotContain("run: mvn ");
        assertThat(wrapper)
            .contains("distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.2/apache-maven-3.10.2-bin.zip")
            .contains("distributionSha256Sum=7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df")
            .doesNotContain("maven.aliyun.com");
        assertThat(pom)
            .contains("<artifactId>maven-compiler-plugin</artifactId>")
            .contains("<showDeprecation>true</showDeprecation>")
            .contains("<failOnWarning>true</failOnWarning>")
            .contains("<arg>-Xlint:all</arg>")
            .doesNotContain("<arg>-Xlint:unchecked</arg>")
            .contains("<propertyName>jacoco.agent.argLine</propertyName>")
            .contains("@{jacoco.agent.argLine} -javaagent:${settings.localRepository}/org/mockito/mockito-core/${mockito.version}/mockito-core-${mockito.version}.jar");
        assertThat(readiness)
            .contains("$MavenWrapper = Join-Path $BackendDir \"mvnw\"")
            .contains("$MavenWrapper = Join-Path $BackendDir \"mvnw.cmd\"")
            .contains("-FilePath $MavenWrapper")
            .doesNotContain("-FilePath \"mvn\"");
    }

    @Test
    void releaseWorkflowSerializesProductionDeployments() throws IOException {
        String release = read(".github/workflows/release-images.yml");

        assertThat(release)
            .contains("group: release-images-${{ github.ref }}")
            .contains("group: production-deploy")
            .doesNotContain("cancel-in-progress: true");
        assertThat(release.split("cancel-in-progress: false", -1).length - 1).isEqualTo(2);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void stagingCalibrationSeparatesMergedSourcesAndRejectsFalsePositives() throws Exception {
        String checks = """
            set -euo pipefail
            source "$1"
            risk=c8bcd39760bf8ce75128873b61acf7793fe0b372
            docs=9db67be5669fc43a1dc94fa680677c1ea26f1d6c
            mysql_exec() {
              [[ "$1" == *"task_id = 42 AND current_attempt = 1"* && "$1" == *"RG-AUTH-001"* ]] || return 2
              if [[ "$pr" == 132 ]]; then
                [[ "$1" == *"EmergencyConfigController.java'"*"line_number = 11"* ]] || return 2
              else
                [[ "$1" != *"file_path"* ]] || return 2
              fi
              printf '%s' "$rows"
            }
            rows=$'RULE\\nLLM\\nLLM+RULE\\nRULE+LLM\\nUNKNOWN'
            result=$(calibrate_authorization 132 "$risk" 42)
            [[ "$result" == *"line=11 matches=5 llm_source=1 rule_only=1 consensus=2 other=1" ]]
            rows=LLM+RULE
            [[ "$(calibrate_authorization 132 "$risk" 42)" == *"matches=1 llm_source=0 rule_only=0 consensus=1 other=0" ]]
            if calibrate_authorization 11 "$docs" 42; then exit 3; fi
            rows=''
            if calibrate_authorization 132 "$risk" 42; then exit 4; fi
            calibrate_authorization 11 "$docs" 42
            [[ -z "$(calibrate_authorization 132 "$docs" 42)" ]]
            mysql_exec() { return 2; }
            if calibrate_authorization 11 "$docs" 42; then exit 5; fi
            mysql_exec() {
              [[ "$1" == *"task_id = 42 AND current_attempt = 1"* ]] || return 2
              printf '%s' "$fixture_counts"
            }
            fixture_counts='2|2|1|1|0'
            result=$(check_task_risk 132 42 INFO)
            [[ "$result" == *"observe=2 capped_observe=1 high_or_critical=1 observe_blocking=0" ]]
            if check_task_risk 132 42 HIGH; then exit 6; fi
            fixture_counts='2|1|1|1|0'
            check_task_risk 132 42 HIGH
            fixture_counts='2|1|1|1|1'
            if check_task_risk 132 42 INFO; then exit 7; fi
            fixture_counts='0|0|0|0|0'
            check_task_risk 11 42 INFO
            fixture_counts=''
            if check_task_risk 11 42 INFO; then exit 8; fi
            echo calibration_ok
            """;
        Process process = new ProcessBuilder("bash", "-c", checks, "test",
            repositoryRoot().resolve("performance/remote/run-real-chain-smoke.sh").toString())
            .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        assertThat(output).contains("calibration_ok");
    }

    @Test
    void stagingEstimatesLeaveRoomForTheReadmeAfterObservedCodeUsage() throws IOException {
        String workflow = read(".github/workflows/real-chain-smoke.yml");
        assertThat(workflow).contains("SMOKE_README_CHARS: 6144", "\"$COMPOSE_PROJECT_NAME\" 25000");
        assertThat(read("docker-compose.smoke.yml"))
            .contains("REPOGUARD_LLM_CONTEXT_MAX_README_CHARS: ${SMOKE_README_CHARS:-100000}");
        var estimates = java.util.regex.Pattern.compile("'(132|12|11)\\|[^']+\\|(\\d+)'").matcher(workflow)
            .results().toList();
        assertThat(estimates).extracting(match -> match.group(1)).containsExactly("132", "12", "11");
        int[] tokens = estimates.stream().mapToInt(match -> Integer.parseInt(match.group(2))).toArray();
        assertThat(tokens[0] + tokens[1] + tokens[2]).isLessThanOrEqualTo(25_000);
        // Run 49115947418 stopped here. Run 49111894574 spent 5933 on README.
        assertThat(tokens[2]).isBetween(5_933, 25_000 - 8_223 - 8_762);
    }

    private static String read(String relativePath) throws IOException {
        return Files.readString(repositoryRoot().resolve(relativePath), StandardCharsets.UTF_8);
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.exists(current.resolve(".git")) && Files.isDirectory(current.resolve("repoguard-backend"))) {
                return current;
            }
            current = current.getParent();
        }
        fail("Cannot locate repository root");
        throw new IllegalStateException("unreachable");
    }
}
