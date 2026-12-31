package com.repoguard.agent.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Locks the production configuration chain from the environment template
 * through Compose, application configuration, CI validation, and deployment.
 */
class ProductionConfigurationContractTest {

    private static final List<String> SHARED_CAPACITY_AND_SECURITY_KEYS = List.of(
        "REPOGUARD_SECURITY_ALLOW_PLAINTEXT_SECRETS",
        "REPOGUARD_TRUSTED_PROXY_NETWORKS",
        "REPOGUARD_ADMIN_API_KEY_MIN_LENGTH",
        "REPOGUARD_ADMIN_API_KEY_FAILED_REQUESTS_PER_MINUTE_PER_IP",
        "REPOGUARD_ADMIN_API_KEY_MAX_TRACKED_CLIENTS",
        "REPOGUARD_GITHUB_DIFF_MAX_PAGES",
        "REPOGUARD_GITHUB_DIFF_MAX_FILES",
        "REPOGUARD_GITHUB_DIFF_MAX_TOTAL_BYTES",
        "REPOGUARD_GITHUB_DIFF_MAX_PATCH_BYTES",
        "REPOGUARD_GITHUB_DIFF_TOTAL_TIMEOUT_MS",
        "REPOGUARD_REVIEW_WORKER_CONCURRENCY",
        "REPOGUARD_REVIEW_WORKER_MAX_CONCURRENCY",
        "REPOGUARD_RABBIT_LISTENER_CONCURRENCY",
        "REPOGUARD_RABBIT_LISTENER_MAX_CONCURRENCY",
        "REPOGUARD_REVIEW_EXECUTION_BUDGET_MS",
        "REPOGUARD_REVIEW_PIPELINE_BUDGET_MS",
        "REPOGUARD_REVIEW_PIPELINE_MAX_TOTAL_CHUNKS",
        "REPOGUARD_REVIEW_PIPELINE_MAX_IN_FLIGHT_CHUNKS",
        "REPOGUARD_ASYNC_LLM_CHUNK_THREADS",
        "REPOGUARD_ASYNC_LLM_CHUNK_QUEUE_CAPACITY",
        "REPOGUARD_ASYNC_NOTIFICATION_PUBLISH_THREADS",
        "REPOGUARD_ASYNC_NOTIFICATION_PUBLISH_QUEUE_CAPACITY",
        "REPOGUARD_ASYNC_RECOVERY_THREADS",
        "REPOGUARD_ASYNC_RECOVERY_QUEUE_CAPACITY",
        "REPOGUARD_SCHEDULER_POOL_SIZE",
        "REPOGUARD_SCHEDULER_SHUTDOWN_WAIT",
        "REPOGUARD_LLM_BULKHEAD_MAX_CONCURRENT_CALLS",
        "REPOGUARD_LLM_BULKHEAD_MAX_WAIT_MILLIS"
    );

    @Test
    void logsStackStartsWithoutMetricsAndMetricsOverlayOwnsRemoteWrite() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> observability = yaml(root.resolve("docker-compose.observability.yml"));
        Map<String, Object> alloy = service(observability, "alloy");
        Map<String, Object> metrics = yaml(
            root.resolve("config/observability/docker-compose.metrics.yml")
        );
        Map<String, Object> metricsAlloy = service(metrics, "alloy");

        assertThat(alloy).doesNotContainKey("environment");
        assertThat(stringList(alloy.get("command"))).endsWith("/etc/alloy");
        assertThat(stringList(alloy.get("volumes")))
            .contains("./config/observability/alloy/config.alloy:/etc/alloy/config.alloy:ro")
            .noneMatch(volume -> volume.contains("metrics.alloy"));
        assertThat(alloy.get("mem_limit")).isEqualTo("${ALLOY_MEM_LIMIT:-256m}");

        Map<String, Object> metricsEnvironment = map(metricsAlloy.get("environment"));
        assertThat(metricsEnvironment)
            .containsEntry(
                "METRICS_REMOTE_WRITE_URL",
                "${METRICS_REMOTE_WRITE_URL:?Set METRICS_REMOTE_WRITE_URL when enabling metrics}"
            )
            .containsEntry(
                "METRICS_REMOTE_WRITE_USERNAME",
                "${METRICS_REMOTE_WRITE_USERNAME:?Set METRICS_REMOTE_WRITE_USERNAME when enabling metrics}"
            )
            .containsEntry(
                "METRICS_REMOTE_WRITE_PASSWORD",
                "${METRICS_REMOTE_WRITE_PASSWORD:?Set METRICS_REMOTE_WRITE_PASSWORD when enabling metrics}"
            );
        assertThat(stringList(metricsAlloy.get("volumes")))
            .containsExactly("./config/observability/alloy/metrics.alloy:/etc/alloy/metrics.alloy:ro");
        assertThat(metricsAlloy.get("mem_limit")).isEqualTo("${ALLOY_MEM_LIMIT:-320m}");

        String logConfig = read(root.resolve("config/observability/alloy/config.alloy"));
        String metricsConfig = read(root.resolve("config/observability/alloy/metrics.alloy"));
        assertThat(logConfig)
            .contains("loki.write \"local\"")
            .doesNotContain("prometheus.scrape")
            .doesNotContain("prometheus.remote_write");
        assertThat(metricsConfig)
            .contains("prometheus.scrape \"repoguard_backend\"")
            .contains("metrics_path    = \"/actuator/prometheus\"")
            .contains("prometheus.remote_write \"metrics_store\"")
            .contains("sys.env(\"METRICS_REMOTE_WRITE_URL\")");

        assertThat(networkRuleAction(blockBody(logConfig, "discovery.relabel \"repoguard\"")))
            .isEqualTo("drop");
        assertThat(networkRuleAction(blockBody(metricsConfig, "discovery.relabel \"repoguard_metrics\"")))
            .isEqualTo("keep");
    }

    @Test
    void metricsBridgeKeepsOptionalNetworkOutOfBaseProductionCompose() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> bridge = yaml(root.resolve("docker-compose.metrics-bridge.yml"));
        Map<String, Object> services = map(bridge.get("services"));
        Map<String, Object> observabilityNetwork = map(map(bridge.get("networks")).get("observability"));

        assertThat(services.keySet()).containsExactlyInAnyOrder("backend", "backend-worker");
        assertThat(stringList(map(services.get("backend")).get("networks")))
            .containsExactly("default", "observability");
        assertThat(stringList(map(services.get("backend-worker")).get("networks")))
            .containsExactly("default", "observability");
        assertThat(observabilityNetwork)
            .containsEntry("name", "repoguard_observability")
            .containsEntry("external", true);
        assertThat(yaml(root.resolve("docker-compose.prod.yml"))).doesNotContainKey("networks");
    }

    @Test
    void everyActiveProductionTemplateKeyHasARuntimeConsumer() throws IOException {
        Path root = findRepositoryRoot();
        Set<String> activeKeys = new LinkedHashSet<>();
        Pattern keyPattern = Pattern.compile("^([A-Z][A-Z0-9_]*)=");
        for (String line : read(root.resolve(".env.prod.example")).lines().toList()) {
            Matcher matcher = keyPattern.matcher(line);
            if (matcher.find()) {
                activeKeys.add(matcher.group(1));
            }
        }

        String consumers = String.join(
            "\n",
            read(root.resolve("docker-compose.prod.yml")),
            read(root.resolve("config/observability/docker-compose.metrics.yml")),
            read(root.resolve("scripts/deploy-prod.sh"))
        );
        assertThat(activeKeys).isNotEmpty();
        assertThat(activeKeys)
            .allSatisfy(key -> assertThat(consumers)
                .as("runtime consumer for .env key %s", key)
                .contains(key));
    }

    @Test
    void backendAndWorkerShareProductionCapacityAndSecurityMappings() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> production = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> backendEnvironment = environment(production, "backend");
        Map<String, Object> workerEnvironment = environment(production, "backend-worker");
        Set<String> serviceSpecificKeys = Set.of(
            "JAVA_TOOL_OPTIONS",
            "SPRING_FLYWAY_ENABLED",
            "REPOGUARD_RUNTIME_ROLE",
            "REPOGUARD_API_INSTANCE_COUNT",
            "REPOGUARD_AUTH_REGISTRATION_ENABLED",
            "REPOGUARD_REVIEW_PROGRESS_STREAM_ENABLED",
            "REPOGUARD_PREFLIGHT_LLM_ENABLED",
            "SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE",
            "SPRING_DATASOURCE_HIKARI_MINIMUMIDLE"
        );

        assertThat(backendEnvironment).containsKeys(SHARED_CAPACITY_AND_SECURITY_KEYS.toArray(String[]::new));
        for (String key : SHARED_CAPACITY_AND_SECURITY_KEYS) {
            assertThat(workerEnvironment.get(key))
                .as("Worker mapping for %s", key)
                .isEqualTo(backendEnvironment.get(key));
        }
        assertThat(workerEnvironment.keySet()).containsAll(backendEnvironment.keySet());
        assertThat(backendEnvironment).containsEntry(
            "REPOGUARD_REVIEW_PROGRESS_STREAM_ENABLED",
            "${REPOGUARD_REVIEW_PROGRESS_STREAM_ENABLED:-false}"
        );
        assertThat(workerEnvironment)
            .containsEntry("REPOGUARD_REVIEW_PROGRESS_STREAM_ENABLED", false)
            .containsEntry("REPOGUARD_PREFLIGHT_ENABLED", "${REPOGUARD_PREFLIGHT_ENABLED:-false}")
            .containsEntry("REPOGUARD_PREFLIGHT_LLM_ENABLED", false);
        String template = read(root.resolve(".env.prod.example"));
        for (String key : List.of("REPOGUARD_PREFLIGHT_ENABLED", "REPOGUARD_PREFLIGHT_LLM_ENABLED")) {
            assertThat(backendEnvironment.get(key))
                .as("Preflight API mapping for %s", key)
                .isEqualTo("${" + key + ":-false}");
            assertThat(template).contains(key + "=false");
        }
        for (String key : backendEnvironment.keySet()) {
            if (!serviceSpecificKeys.contains(key)) {
                assertThat(workerEnvironment.get(key))
                    .as("final merged Worker mapping for %s", key)
                    .isEqualTo(backendEnvironment.get(key));
            }
        }
        assertThat(backendEnvironment.get("SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE"))
            .isEqualTo("${API_DB_MAX_POOL_SIZE:-8}");
        assertThat(workerEnvironment.get("SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE"))
            .isEqualTo("${WORKER_DB_MAX_POOL_SIZE:-4}");
        assertThat(service(production, "backend").get("secrets"))
            .isEqualTo(service(production, "backend-worker").get("secrets"));
        assertThat(read(root.resolve("docker-compose.prod.yml")))
            .contains("x-backend-environment: &backend-environment")
            .contains("x-backend-secrets: &backend-secrets")
            .contains("<<: *backend-environment")
            .contains("secrets: *backend-secrets")
            .doesNotContain("SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT_MS")
            .doesNotContain("SPRING_DATASOURCE_HIKARI_VALIDATION_TIMEOUT_MS")
            .doesNotContain("SPRING_DATASOURCE_HIKARI_IDLE_TIMEOUT_MS")
            .doesNotContain("SPRING_DATASOURCE_HIKARI_MAX_LIFETIME_MS")
            .doesNotContain("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE")
            .doesNotContain("SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE");

        String application = read(
            root.resolve("repoguard-backend/src/main/resources/application.yml")
        );
        String runtimeContract = read(
            root.resolve(
                "repoguard-backend/src/main/java/com/repoguard/agent/config/RuntimeRoleContract.java"
            )
        );
        Set<String> mappedKeys = new LinkedHashSet<>();
        // The explicit gateway is immutable process configuration consumed before HTTP clients start.
        String transportConfiguration = read(root.resolve(
            "repoguard-backend/src/main/java/com/repoguard/agent/external/ExternalHttpRequestFactory.java"));
        mappedKeys.addAll(repoguardKeys(backendEnvironment));
        mappedKeys.addAll(repoguardKeys(workerEnvironment));
        assertThat(mappedKeys)
            .allSatisfy(key -> assertThat(application + runtimeContract + transportConfiguration)
                .as("application consumer for Compose key %s", key)
                .contains(key));
    }

    @Test
    void singleHostProductionDefaultsToSplitRolesAndBoundedWorkerCapacity() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> production = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> mysql = service(production, "mysql");
        Map<String, Object> rabbitmq = service(production, "rabbitmq");
        Map<String, Object> backend = service(production, "backend");
        Map<String, Object> worker = service(production, "backend-worker");
        Map<String, Object> backendEnvironment = environment(production, "backend");
        Map<String, Object> workerEnvironment = environment(production, "backend-worker");
        String template = read(root.resolve(".env.prod.example"));
        String deploy = read(root.resolve("scripts/deploy-prod.sh"));
        String application = read(root.resolve("repoguard-backend/src/main/resources/application.yml"));

        assertThat(template)
            .contains("COMPOSE_PROFILES=worker-split")
            .contains("REPOGUARD_RUNTIME_ROLE=api")
            .contains("REPOGUARD_DEPLOYMENT_MODE=split")
            .contains("REPOGUARD_API_INSTANCE_COUNT=1")
            .contains("REPOGUARD_REVIEW_WORKER_CONCURRENCY=1")
            .contains("REPOGUARD_REVIEW_WORKER_MAX_CONCURRENCY=1")
            .contains("REPOGUARD_RABBIT_LISTENER_CONCURRENCY=1")
            .contains("REPOGUARD_RABBIT_LISTENER_MAX_CONCURRENCY=1")
            .contains("REPOGUARD_REVIEW_PIPELINE_MAX_IN_FLIGHT_CHUNKS=2")
            .contains("REPOGUARD_ASYNC_LLM_CHUNK_THREADS=2")
            .contains("REPOGUARD_LLM_BULKHEAD_MAX_CONCURRENT_CALLS=3")
            .contains("REPOGUARD_SCHEDULER_POOL_SIZE=2");
        assertThat(deploy)
            .contains("COMPOSE_PROFILES=\"${COMPOSE_PROFILES:-worker-split}\"")
            .contains("validate_split_runtime_mode")
            .contains("validate_split_runtime_mode\nvalidate_production_data_routing");

        assertThat(mysql)
            .containsEntry("mem_limit", "${MYSQL_MEM_LIMIT:-640m}")
            .containsEntry("cpu_shares", "${MYSQL_CPU_SHARES:-768}");
        assertThat(rabbitmq)
            .containsEntry("mem_limit", "${RABBITMQ_MEM_LIMIT:-256m}")
            .containsEntry("cpu_shares", "${RABBITMQ_CPU_SHARES:-512}");
        assertThat(backend)
            .containsEntry("mem_limit", "${BACKEND_MEM_LIMIT:-448m}")
            .containsEntry("cpu_shares", "${BACKEND_CPU_SHARES:-1024}");
        assertThat(backendEnvironment)
            .containsEntry("JAVA_TOOL_OPTIONS", "${JAVA_TOOL_OPTIONS:--XX:MaxRAMPercentage=60 -XX:+UseSerialGC}");
        assertThat(worker)
            .containsEntry("mem_limit", "${WORKER_MEM_LIMIT:-704m}")
            .containsEntry("cpus", "${WORKER_CPU_LIMIT:-1.0}")
            .containsEntry("cpu_shares", "${WORKER_CPU_SHARES:-512}");
        assertThat(stringList(worker.get("profiles"))).containsExactly("worker-split");
        assertThat(workerEnvironment)
            .containsEntry("JAVA_TOOL_OPTIONS", "${WORKER_JAVA_TOOL_OPTIONS:--XX:MaxRAMPercentage=65 -XX:+UseSerialGC}")
            .containsEntry("REPOGUARD_RUNTIME_ROLE", "worker")
            .containsEntry("REPOGUARD_API_INSTANCE_COUNT", 0);
        assertThat(backendEnvironment)
            .containsEntry("REPOGUARD_REVIEW_WORKER_CONCURRENCY", "${REPOGUARD_REVIEW_WORKER_CONCURRENCY:-1}")
            .containsEntry("REPOGUARD_REVIEW_WORKER_MAX_CONCURRENCY", "${REPOGUARD_REVIEW_WORKER_MAX_CONCURRENCY:-1}")
            .containsEntry("REPOGUARD_RABBIT_LISTENER_CONCURRENCY", "${REPOGUARD_RABBIT_LISTENER_CONCURRENCY:-1}")
            .containsEntry("REPOGUARD_RABBIT_LISTENER_MAX_CONCURRENCY", "${REPOGUARD_RABBIT_LISTENER_MAX_CONCURRENCY:-1}")
            .containsEntry("REPOGUARD_REVIEW_PIPELINE_MAX_IN_FLIGHT_CHUNKS", "${REPOGUARD_REVIEW_PIPELINE_MAX_IN_FLIGHT_CHUNKS:-2}")
            .containsEntry("REPOGUARD_ASYNC_LLM_CHUNK_THREADS", "${REPOGUARD_ASYNC_LLM_CHUNK_THREADS:-2}")
            .containsEntry("REPOGUARD_LLM_BULKHEAD_MAX_CONCURRENT_CALLS", "${REPOGUARD_LLM_BULKHEAD_MAX_CONCURRENT_CALLS:-3}");
        assertThat(application)
            .contains("size: ${REPOGUARD_SCHEDULER_POOL_SIZE:2}")
            .contains("max-in-flight-chunks: ${REPOGUARD_REVIEW_PIPELINE_MAX_IN_FLIGHT_CHUNKS:2}")
            .contains("llm-chunk-threads: ${REPOGUARD_ASYNC_LLM_CHUNK_THREADS:2}")
            .contains("bulkhead-max-concurrent-calls: ${REPOGUARD_LLM_BULKHEAD_MAX_CONCURRENT_CALLS:3}");
    }

    @Test
    void jdbcBatchingAndFileBackedSecretsArePartOfProductionModels() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> production = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> backendEnvironment = environment(production, "backend");
        Map<String, Object> workerEnvironment = environment(production, "backend-worker");
        List<String> fileBackedEnvironmentKeys = List.of(
            "SPRING_DATASOURCE_PASSWORD",
            "REPOGUARD_SECURITY_ENCRYPTION_KEY",
            "REPOGUARD_SECURITY_ENCRYPTION_SALT",
            "REPOGUARD_AUTH_TOKEN_SECRET",
            "REPOGUARD_ADMIN_API_KEY",
            "REPOGUARD_GITHUB_WEBHOOK_SECRET"
        );

        for (Map<String, Object> environment : List.of(backendEnvironment, workerEnvironment)) {
            assertThat(environment.get("SPRING_DATASOURCE_URL").toString())
                .startsWith("${SPRING_DATASOURCE_URL:-jdbc:mysql://")
                .contains("rewriteBatchedStatements=true");
            assertThat(environment.get("SPRING_RABBITMQ_PASSWORD").toString()).contains(":?");
            assertThat(environment).doesNotContainKeys(fileBackedEnvironmentKeys.toArray(String[]::new));
            assertThat(environment.get("REPOGUARD_SECURITY_ENCRYPTION_KEY_ID").toString()).contains(":?");
        }

        assertThat(environment(production, "mysql"))
            .containsEntry("MYSQL_ROOT_PASSWORD_FILE", "/run/secrets/mysql.root-password")
            .containsEntry("MYSQL_PASSWORD_FILE", "/run/secrets/spring.datasource.password")
            .doesNotContainKeys("MYSQL_ROOT_PASSWORD", "MYSQL_PASSWORD");
        assertThat(environment(production, "rabbitmq").get("RABBITMQ_DEFAULT_PASS").toString())
            .contains(":?");

        Map<String, Object> secrets = map(production.get("secrets"));
        assertThat(secrets.keySet()).containsExactlyInAnyOrder(
            "mysql_root_password",
            "mysql_password",
            "security_encryption_key",
            "security_encryption_salt",
            "auth_token_secret",
            "admin_api_key",
            "github_webhook_secret"
        );
        assertThat(secrets)
            .allSatisfy((name, value) -> assertThat(map(value).get("file").toString())
                .as("fail-fast file setting for %s", name)
                .contains(":?"));
        assertThat(service(production, "backend").get("secrets").toString())
            .contains(
                "spring.datasource.password",
                "repoguard.security.encryption-key",
                "repoguard.security.encryption-salt",
                "repoguard.auth.token-secret",
                "app.security.admin-api-key.key",
                "app.github.webhook.secret"
            );
        assertThat(read(root.resolve("repoguard-backend/src/main/resources/application-prod.yml")))
            .contains("import: optional:configtree:/run/secrets/");
        assertThat(read(root.resolve(".env.prod.example")))
            .contains("MYSQL_ROOT_PASSWORD_FILE=./secrets/mysql.root-password")
            .contains("REPOGUARD_AUTH_TOKEN_SECRET_FILE=./secrets/repoguard.auth.token-secret")
            .doesNotContain("\nMYSQL_ROOT_PASSWORD=", "\nMYSQL_PASSWORD=")
            .doesNotContain("\nREPOGUARD_ADMIN_API_KEY=", "\nREPOGUARD_GITHUB_WEBHOOK_SECRET=");

        Map<String, Object> smoke = yaml(root.resolve("docker-compose.smoke.yml"));
        assertThat(environment(smoke, "backend").get("SPRING_DATASOURCE_URL").toString())
            .contains("rewriteBatchedStatements=true");
        Map<String, Object> ip = yaml(root.resolve("docker-compose.prod.yml"));
        assertThat(environment(ip, "backend").get("SPRING_DATASOURCE_URL").toString())
            .contains("rewriteBatchedStatements=true");
        assertThat(read(root.resolve("repoguard-backend/src/main/resources/application-dev.yml")))
            .contains("rewriteBatchedStatements=true");
        assertThat(read(root.resolve("repoguard-backend/src/main/resources/application-test.yml")))
            .contains("rewriteBatchedStatements=true");
        assertThat(read(root.resolve(".github/workflows/pr-quality.yml")))
            .contains("rewriteBatchedStatements=true");
    }

    @Test
    void webhookBranchPolicyHasNoSharedTestDefaultAndFailsFastInProduction() throws IOException {
        Path root = findRepositoryRoot();
        String application = read(root.resolve("repoguard-backend/src/main/resources/application.yml"));
        String testApplication = read(
            root.resolve("repoguard-backend/src/main/resources/application-test.yml")
        );
        String properties = read(
            root.resolve(
                "repoguard-backend/src/main/java/com/repoguard/agent/github/webhook/GithubWebhookProperties.java"
            )
        );
        Map<String, Object> production = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> ip = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> smoke = yaml(root.resolve("docker-compose.smoke.yml"));
        String template = read(root.resolve(".env.prod.example"));
        String key = "REPOGUARD_GITHUB_WEBHOOK_ALLOWED_HEAD_BRANCHES";

        assertThat(application)
            .contains("allowed-head-branches: ${" + key + ":}")
            .doesNotContain(key + ":PRAgent-test");
        assertThat(properties)
            .contains("private List<String> allowedHeadBranches = new ArrayList<>();")
            .doesNotContain("List.of(\"PRAgent-test\")");
        assertThat(testApplication).contains("allowed-head-branches:", "- PRAgent-test");
        for (String service : List.of("backend", "backend-worker")) {
            assertThat(environment(production, service).get(key).toString()).contains(":?");
        }
        assertThat(environment(ip, "backend").get(key).toString()).contains(":?");
        assertThat(environment(smoke, "backend")).containsEntry(key, "PRAgent-test");
        assertThat(template).contains(key + "=main");
    }

    @Test
    void deploymentAndCiKeepTheOptionalMetricsTopology() throws IOException {
        Path root = findRepositoryRoot();
        String deploy = read(root.resolve("scripts/deploy-prod.sh"));
        String release = read(root.resolve(".github/workflows/release-images.yml"));
        String prQuality = read(root.resolve(".github/workflows/pr-quality.yml"));
        String observabilitySecurity = read(
            root.resolve(".github/workflows/production-observability-security.yml")
        );

        assertThat(deploy)
            .contains("COMPOSE_ADDITIONAL_FILES")
            .contains("COMPOSE_PATH_SEPARATOR=:")
            .contains("docker network inspect repoguard_observability")
            .contains("docker-compose.metrics-bridge.yml");
        assertThat(release)
            .contains("run_transfer docker-compose.metrics-bridge.yml")
            .contains("'${asset_backup_dir}/docker-compose.metrics-bridge.yml'");
        for (String workflow : List.of(release, prQuality)) {
            assertThat(workflow)
                .contains("docker-compose.smoke.yml")
                .contains("docker-compose.metrics-bridge.yml")
                .contains("docker-compose.observability.yml")
                .contains("config/observability/docker-compose.metrics.yml");
        }
        assertThat(observabilitySecurity)
            .contains("validate /etc/alloy/config.alloy")
            .contains("validate /etc/alloy")
            .contains("alloy/metrics.alloy");
    }

    @Test
    void ciGeneratesRuntimeSecretsInsteadOfEmbeddingReusableCredentials() throws IOException {
        Path root = findRepositoryRoot();
        String prQuality = read(root.resolve(".github/workflows/pr-quality.yml"));
        String release = read(root.resolve(".github/workflows/release-images.yml"));

        for (String workflow : List.of(prQuality, release)) {
            assertThat(workflow)
                .contains("Generate ephemeral validation secrets")
                .contains("Exercise production deployment preflight")
                .contains("PREFLIGHT_ONLY=true")
                .contains("encryption_key=\"CI!1-$(openssl rand -hex 32)\"")
                .contains("install -d -m 700 \"${secret_dir}\"")
                .contains("printf '%s' \"${value}\" > \"${path}\"")
                .contains("chmod 444 \"${path}\"")
                .contains("write_secret MYSQL_ROOT_PASSWORD_FILE mysql.root-password")
                .contains("write_secret REPOGUARD_AUTH_TOKEN_SECRET_FILE repoguard.auth.token-secret")
                .contains("write_secret REPOGUARD_GITHUB_WEBHOOK_SECRET_FILE app.github.webhook.secret")
                .doesNotContain("Validation-Encryption-Key-2026")
                .doesNotContain("Validation-Auth-Token-2026")
                .doesNotContain("Validation-Admin-Key-2026")
                .doesNotContain("Validation-Webhook-Secret-2026");
        }
        assertThat(release)
            .contains("name: Verify non-root backend secret mount access")
            .contains("test \"$(id -u)\" != \"0\"")
            .contains("/run/secrets/app.security.admin-api-key.key");
        assertThat(prQuality)
            .contains("Generate ephemeral integration secrets")
            .contains("REPOGUARD_AUTH_TOKEN_SECRET=$(openssl rand -hex 32)")
            .doesNotContain("Integration-Key-2026!abc123XYZ-secure")
            .doesNotContain("Integration-Auth-Token-2026!abc123XYZ")
            .doesNotContain("Integration-Admin-Key-2026!abc123XYZ");
    }

    @Test
    void gitleaksPinsPrPushAndFullHistoryScanningWithFingerprintOnlyExceptions() throws IOException {
        Path root = findRepositoryRoot();
        String action = "gitleaks/gitleaks-action@e0c47f4f8be36e29cdc102c57e68cb5cbf0e8d1e";
        String prQuality = read(root.resolve(".github/workflows/pr-quality.yml"));
        String release = read(root.resolve(".github/workflows/release-images.yml"));
        String history = read(root.resolve(".github/workflows/secret-history-scan.yml"));

        for (String workflow : List.of(prQuality, release, history)) {
            assertThat(workflow)
                .contains(action)
                .contains("fetch-depth: 0")
                .contains("GITLEAKS_VERSION: 8.30.1")
                .contains("GITLEAKS_ENABLE_UPLOAD_ARTIFACT: \"false\"");
        }
        assertThat(history).contains("schedule:", "workflow_dispatch:");

        List<String> ignoredFingerprints = read(root.resolve(".gitleaksignore"))
            .lines()
            .map(String::trim)
            .filter(line -> !line.isEmpty() && !line.startsWith("#"))
            .toList();
        assertThat(ignoredFingerprints).containsExactly(
            "adb052dff215ba677c2e3496269facd5dfbd3127:.github/workflows/pr-quality.yml:generic-api-key:39",
            "adb052dff215ba677c2e3496269facd5dfbd3127:.github/workflows/release-images.yml:generic-api-key:77",
            "e884d8c4a5c760a415837a7ddb2927f0f33ebe59:repoguard-backend/src/test/java/com/repoguard/agent/external/ExternalHttpFailureDetailTest.java:generic-api-key:31",
            "8284ce355d3f6fe4c5727e240d3c0430e6838e90:repoguard-backend/src/test/java/com/repoguard/agent/review/SensitiveLiteralRuleTest.java:generic-api-key:30",
            "1907d4525bb09428d7b4fd6b7d8c90d9582891e0:repoguard-backend/src/test/java/com/repoguard/agent/common/SensitiveTextSanitizerTest.java:private-key:72",
            "c32da764242d4ff2ed8ebaae26bf2056a1696fff:repoguard-backend/src/test/java/com/repoguard/agent/review/config/DeclarativeRuleDryRunServiceTest.java:generic-api-key:110",
            "a313b628313b2f31fde7e160a5599477e423f432:repoguard-backend/src/test/java/com/repoguard/agent/review/config/DeclarativeRuleDryRunServiceTest.java:generic-api-key:110",
            "0ea128d29b3b62468e4ccfe7daabb9c0e56e4500:scripts/pr350-evidence/Pr345Job.java:generic-api-key:23",
            "5522ccc1e437d8e36ab494d39c230bdc814840b9:.github/workflows/staging-real-chain.yml:generic-api-key:63",
            "fa97a401462e0917d46301102af8716c6197cb66:.github/workflows/real-chain-smoke.yml:generic-api-key:702"
        );
    }

    @Test
    void serverBootstrapUsesSecureRandomnessAndCreatesFileBackedSecrets() throws IOException {
        String bootstrap = read(findRepositoryRoot().resolve("scripts/bootstrap-docker-server.sh"));

        assertThat(bootstrap)
            .contains("openssl rand -base64 48")
            .contains("/dev/urandom")
            .contains("printf '%s' \"$value\" > \"$target\"")
            .contains("chmod 444 \"$target\"")
            .contains("MYSQL_ROOT_PASSWORD_FILE=./secrets/mysql.root-password")
            .contains("REPOGUARD_SECURITY_ENCRYPTION_KEY_FILE=./secrets/repoguard.security.encryption-key")
            .contains("REPOGUARD_GITHUB_WEBHOOK_SECRET_FILE=./secrets/app.github.webhook.secret")
            .doesNotContain("date +%s%N");
    }

    @Test
    void developmentInfrastructurePortsAreOnlyPublishedOnLoopback() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> development = yaml(root.resolve("repoguard-backend/docker-compose.yml"));

        assertThat(stringList(service(development, "mysql").get("ports")))
            .containsExactly("127.0.0.1:3306:3306");
        assertThat(stringList(service(development, "rabbitmq").get("ports")))
            .containsExactly(
                "127.0.0.1:5672:5672",
                "127.0.0.1:15672:15672"
            );
    }

    @Test
    void productionHealthProbesSeparateLivenessFromDependencyReadiness() throws IOException {
        Path root = findRepositoryRoot();
        String application = read(root.resolve("repoguard-backend/src/main/resources/application.yml"));
        Map<String, Object> production = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> ipDeployment = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> smoke = yaml(root.resolve("docker-compose.smoke.yml"));

        assertThat(application)
            .contains("show-details: never")
            .contains("readiness:\n          include: readinessState,db,rabbit");
        for (String serviceName : List.of("backend", "backend-worker")) {
            assertThat(stringList(map(service(production, serviceName).get("healthcheck")).get("test")).toString())
                .contains("/actuator/health/readiness");
        }
        assertThat(stringList(map(service(ipDeployment, "backend").get("healthcheck")).get("test")).toString())
            .contains("/actuator/health/readiness");
        assertThat(stringList(map(service(smoke, "backend").get("healthcheck")).get("test")).toString())
            .contains("/actuator/health/readiness");

        assertThat(read(root.resolve("Caddyfile")))
            .contains("@health path /healthz")
            .doesNotContain("/actuator/health");
        assertThat(read(root.resolve("repoguard-frontend/nginx.ip.conf")))
            .contains("location /actuator/health")
            .contains("location ~ ^/actuator/(?!health(?:/|$))");
        assertThat(read(root.resolve(".env.prod.example")))
            .contains("HEALTH_URL=http://127.0.0.1/healthz");
        assertThat(read(root.resolve("scripts/deploy-prod.sh")))
            .contains("HEALTH_URL=\"${HEALTH_URL:-http://127.0.0.1/healthz}\"");
        assertThat(read(root.resolve(".github/workflows/release-images.yml")))
            .contains("${HEALTH_URL:-http://127.0.0.1/healthz}");

        String observation = read(root.resolve(".github/workflows/production-observation.yml"));
        assertThat(observation)
            .contains(
                "probe_endpoint \"liveness\" \"/actuator/health/liveness\" \"200\" \"health_up\" \"dynamic\"",
                "probe_endpoint \"readiness\" \"/actuator/health/readiness\" \"200\" \"health_up\" \"dynamic\""
            )
            .doesNotContain("probe_endpoint \"health\" \"/actuator/health\"");
    }

    @Test
    void observabilityLogsCoverApiAndWorkerAcrossCollectionInventoryAndDashboard() throws IOException {
        Path root = findRepositoryRoot();
        String alloy = read(root.resolve("config/observability/alloy/config.alloy"));
        String inventory = read(root.resolve(".github/workflows/production-observability-inventory.yml"));
        String dashboard = read(
            root.resolve(
                "config/observability/grafana/provisioning/dashboards/repoguard-review-observability.json"
            )
        );

        assertThat(alloy)
            .contains("/(repoguard-backend|repoguard-backend-worker|repoguard-frontend|repoguard-caddy)");
        assertThat(inventory)
            .contains("LOKI_BACKEND_CONTAINER_LABEL_OK")
            .contains("LOKI_WORKER_CONTAINER_LABEL_OK")
            .contains("repoguard-backend-worker")
            .contains("running_backend_image=\"")
            .contains("running_frontend_image=\"")
            .contains("running_cors_origins=\"")
            .contains("running_frontend_server_name=\"")
            .contains("PRODUCTION_COMPOSE_IMAGE_SOURCE=running_containers")
            .contains("PRODUCTION_COMPOSE_RUNTIME_SOURCE=running_containers")
            .contains("BACKEND_IMAGE=\"${running_backend_image}\"")
            .contains("FRONTEND_IMAGE=\"${running_frontend_image}\"")
            .contains("APP_CORS_ALLOWED_ORIGINS=\"${running_cors_origins}\"")
            .contains("REPOGUARD_FRONTEND_SERVER_NAME=\"${running_frontend_server_name}\"");
        assertThat(dashboard)
            .contains("Filter API and worker logs")
            .contains("{container=~\\\"repoguard-backend(-worker)?\\\"}")
            .doesNotContain("{container=\\\"repoguard-backend\\\"}");
    }

    @Test
    void prometheusEndpointAndRegistryAreEnabledWithoutEmbeddingCredentials() throws IOException {
        Path root = findRepositoryRoot();
        String application = read(
            root.resolve("repoguard-backend/src/main/resources/application.yml")
        );
        String pom = read(root.resolve("repoguard-backend/pom.xml"));
        String template = read(root.resolve(".env.prod.example"));

        assertThat(application)
            .contains("include: health,info,metrics,prometheus")
            .contains("secure-cookies: ${REPOGUARD_AUTH_SECURE_COOKIES:true}");
        assertThat(pom).contains("<artifactId>micrometer-registry-prometheus</artifactId>");
        for (String line : template.lines().toList()) {
            if (line.startsWith("METRICS_REMOTE_WRITE_")) {
                assertThat(line)
                    .as("remote-write credentials must stay empty in the template")
                    .endsWith("=");
            }
        }
    }

    @Test
    void schedulerAndNetworkRecoveryWorkHaveIndependentBoundedCapacity() throws IOException {
        Path root = findRepositoryRoot();
        String application = read(root.resolve("repoguard-backend/src/main/resources/application.yml"));
        String notificationCompensator = read(root.resolve(
            "repoguard-backend/src/main/java/com/repoguard/agent/notification/publish/"
                + "NotificationEventPublishCompensator.java"
        ));
        String reviewPublishCompensator = read(root.resolve(
            "repoguard-backend/src/main/java/com/repoguard/agent/messaging/"
                + "ReviewTaskPublishCompensator.java"
        ));
        String reviewRecoveryCompensator = read(root.resolve(
            "repoguard-backend/src/main/java/com/repoguard/agent/worker/"
                + "ReviewTaskRecoveryCompensator.java"
        ));
        String notificationCoordinator = read(root.resolve(
            "repoguard-backend/src/main/java/com/repoguard/agent/notification/publish/"
                + "NotificationEventPublishCoordinator.java"
        ));

        assertThat(application)
            .contains("size: ${REPOGUARD_SCHEDULER_POOL_SIZE:2}")
            .contains("notification-publish-threads: ${REPOGUARD_ASYNC_NOTIFICATION_PUBLISH_THREADS:2}")
            .contains("recovery-threads: ${REPOGUARD_ASYNC_RECOVERY_THREADS:3}");
        for (String source : List.of(
            notificationCompensator,
            reviewPublishCompensator,
            reviewRecoveryCompensator
        )) {
            assertThat(source)
                .contains("RecoveryWorkDispatcher")
                .contains("recoveryWorkDispatcher.submit(");
        }
        assertThat(reviewPublishCompensator).contains("reviewTaskPublisher.publishOnce(");
        assertThat(reviewRecoveryCompensator).contains("reviewTaskPublisher.publishOnce(");
        assertThat(notificationCoordinator).contains("eventPublisher.publishOnce(");
    }

    @Test
    void applicationContainersAreHealthCheckedAndLeastPrivilege() throws IOException {
        Path root = findRepositoryRoot();
        Map<String, Object> production = yaml(root.resolve("docker-compose.prod.yml"));
        Map<String, Object> ipDeployment = yaml(root.resolve("docker-compose.prod.yml"));

        for (String serviceName : List.of("backend", "backend-worker", "frontend", "caddy")) {
            assertLeastPrivilegeApplicationContainer(production, serviceName);
            assertThat(map(service(production, serviceName).get("healthcheck")))
                .as("production healthcheck for %s", serviceName)
                .containsKey("test");
        }
        for (String serviceName : List.of("backend", "frontend")) {
            assertLeastPrivilegeApplicationContainer(ipDeployment, serviceName);
            assertThat(map(service(ipDeployment, serviceName).get("healthcheck")))
                .as("IP deployment healthcheck for %s", serviceName)
                .containsKey("test");
        }

        Map<String, Object> frontendDependency = map(map(service(production, "caddy").get("depends_on"))
            .get("frontend"));
        assertThat(frontendDependency).containsEntry("condition", "service_healthy");
        assertThat(stringList(map(service(production, "frontend").get("healthcheck")).get("test")).toString())
            .contains("/healthz");
        assertThat(stringList(map(service(production, "caddy").get("healthcheck")).get("test")).toString())
            .contains("/healthz");
        assertThat(read(root.resolve("repoguard-frontend/nginx.ip.conf")))
            .contains("location = /healthz")
            .contains("return 200 \"ok\\n\"");
        assertThat(read(root.resolve("Caddyfile")))
            .contains("path /healthz")
            .contains("respond \"ok\" 200");
    }

    private void assertLeastPrivilegeApplicationContainer(
        Map<String, Object> compose,
        String serviceName
    ) {
        Map<String, Object> application = service(compose, serviceName);
        assertThat(application)
            .as("least-privilege configuration for %s", serviceName)
            .containsEntry("read_only", true);
        assertThat(stringList(application.get("cap_drop"))).containsExactly("ALL");
        assertThat(stringList(application.get("security_opt"))).contains("no-new-privileges:true");
        assertThat(stringList(application.get("tmpfs"))).isNotEmpty();

        Map<String, Object> logging = map(application.get("logging"));
        assertThat(logging).containsEntry("driver", "json-file");
        assertThat(map(logging.get("options"))).containsKeys("max-size", "max-file");
    }

    private Set<String> repoguardKeys(Map<String, Object> environment) {
        Set<String> keys = new LinkedHashSet<>();
        environment.keySet().stream()
            .filter(key -> key.startsWith("REPOGUARD_"))
            .forEach(keys::add);
        return keys;
    }

    private String networkRuleAction(String relabelBody) {
        Matcher matcher = Pattern.compile(
            "source_labels\\s*=\\s*\\[\"__meta_docker_network_name\"]"
                + ".*?regex\\s*=\\s*\"repoguard_observability\""
                + ".*?action\\s*=\\s*\"(\\w+)\"",
            Pattern.DOTALL
        ).matcher(relabelBody);
        assertThat(matcher.find()).as("observability network relabel rule").isTrue();
        return matcher.group(1);
    }

    private String blockBody(String source, String header) {
        int headerIndex = source.indexOf(header);
        assertThat(headerIndex).as("Alloy block " + header).isNotNegative();
        int openingBrace = source.indexOf('{', headerIndex);
        int depth = 0;
        for (int index = openingBrace; index < source.length(); index++) {
            char current = source.charAt(index);
            if (current == '{') {
                depth++;
            } else if (current == '}' && --depth == 0) {
                return source.substring(openingBrace + 1, index);
            }
        }
        fail("Unclosed Alloy block " + header);
        throw new IllegalStateException("unreachable");
    }

    private Map<String, Object> service(Map<String, Object> compose, String serviceName) {
        return map(map(compose.get("services")).get(serviceName));
    }

    private Map<String, Object> environment(Map<String, Object> compose, String serviceName) {
        return map(service(compose, serviceName).get("environment"));
    }

    @Test
    void productionSshWorkflowsRequirePretrustedHostIdentity() throws IOException {
        Path repositoryRoot = findRepositoryRoot();
        String bootstrapAction = read(repositoryRoot.resolve(
            ".github/actions/bootstrap-production-ssh/action.yml"
        ));

        assertThat(bootstrapAction)
            .contains(
                "Missing protected DEPLOY_KNOWN_HOSTS baseline.",
                "Production SSH private key is invalid or encrypted.",
                "DEPLOY_KNOWN_HOSTS has no entry for the expected production SSH target.",
                "Production SSH port must be between 1 and 65535.",
                "ssh-keygen -y -f ~/.ssh/deploy_key",
                "ssh-keygen -l -f ~/.ssh/known_hosts",
                "ssh-keygen -F \"${expected_host}\"",
                "StrictHostKeyChecking yes",
                "BatchMode yes"
            )
            .doesNotContain("ssh-keyscan", "StrictHostKeyChecking no");

        List<String> productionSshWorkflows = List.of(
            "production-mysql-binlog-archive.yml",
            "production-mysql-backup.yml",
            "production-mysql-legacy-backups.yml",
            "production-observability-inventory.yml",
            "production-observability-log-stack-upgrade.yml",
            "production-observability-grafana-upgrade.yml",
            "worker-concurrency-retest.yml",
            "release-images.yml",
            "real-chain-smoke.yml"
        );

        for (String workflowName : productionSshWorkflows) {
            String workflow = read(repositoryRoot.resolve(".github/workflows").resolve(workflowName));
            assertThat(workflow)
                .as("production SSH contract for %s", workflowName)
                .contains(
                    "uses: ./.github/actions/bootstrap-production-ssh",
                    "deploy-known-hosts: ${{ secrets.DEPLOY_KNOWN_HOSTS }}"
                )
                .doesNotContain("ssh-keyscan", "StrictHostKeyChecking no");
        }
    }

    @Test
    void hostObservationInstallationRequiresManualConfirmationOnMain() throws IOException {
        Path root = findRepositoryRoot();
        Path file = root.resolve(".github/workflows/production-observability-inventory.yml");
        var workflow = yaml(file);
        var triggers = map(workflow.getOrDefault("on", workflow.get(Boolean.TRUE)));
        assertThat(triggers).containsOnlyKeys("workflow_dispatch");
        var inputs = map(map(triggers.get("workflow_dispatch")).get("inputs"));
        assertThat(map(inputs.get("host_operation"))).containsEntry("default", "inventory")
            .containsEntry("options", List.of("inventory", "status", "install", "upgrade", "install-audit", "audit-status"));
        assertThat(map(workflow.get("permissions"))).containsOnlyKeys("contents").containsEntry("contents", "read");
        assertThat(map(map(workflow.get("jobs")).get("inventory")).get("if").toString())
            .isEqualTo("${{ inputs.host_operation == 'inventory' || inputs.host_operation == '' }}");
        var job = map(map(workflow.get("jobs")).get("host-observation"));
        assertThat(job).containsEntry("environment", "production");
        assertThat(job.get("if").toString()).contains("inputs.capacity_only == false", "github.ref == 'refs/heads/main'",
            "inputs.host_operation == 'status'", "inputs.host_operation == 'install' && inputs.confirmation == 'INSTALL-HOST-OBSERVATION'",
            "inputs.host_operation == 'upgrade' && inputs.confirmation == 'UPGRADE-HOST-OBSERVATION'",
            "inputs.host_operation == 'audit-status'", "inputs.host_operation == 'install-audit' && inputs.confirmation == 'INSTALL-DAILY-AUDIT'");
        assertThat(job.get("steps").toString()).containsSubsequence("python3 -I -B - status", "exit 0",
            "== install &&", "== upgrade &&", "action=UPGRADE-HOST-OBSERVATION", "sha256sum --check --status", "bash scripts/install-host-observation.sh")
            .doesNotContain("disk-notify", "deploy-prod.sh", "incremental-guard", "systemctl restart");
        assertThat(job.get("steps").toString()).containsSubsequence(
            "== install-audit &&", "action=INSTALL-DAILY-AUDIT", "action=DAILY-AUDIT-STATUS",
            "host-daily-audit.py", "repoguard-host-{observation,daily-audit}", "sha256sum --check --status");
        assertThat(read(root.resolve("scripts/install-host-observation.sh"))).containsSubsequence(
            "fail audit_already_present", "trap audit_rollback EXIT", "fail unexpected_audit_unit",
            "systemctl start", "systemctl enable --now", "audit_status", "daily_audit=verified");
        assertThat(read(root.resolve("scripts/install-host-observation.sh"))).containsSubsequence(
            "flock -n", "fail modified_unit", "fail unmanaged_collector", "trap upgrade_cleanup EXIT",
            "swapping=yes", "mv -fT", "latest > first", "host_upgrade=verified", "timer_sample_timeout");
        assertThat(read(root.resolve("scripts/install-host-observation.sh"))).containsSubsequence(
            "flock -n", "systemd-analyze verify", "trap rollback EXIT", "systemctl start",
            "host_install=unhealthy_first_sample", "systemctl enable --now", "host_install=verified");
    }

    @Test
    void scheduledBackupOperationsAreManualAndSeparateFromRelease() throws IOException {
        Path root = findRepositoryRoot();
        Path file = root.resolve(".github/workflows/production-mysql-legacy-backups.yml");
        var workflow = yaml(file);
        var triggers = map(workflow.getOrDefault("on", workflow.get(Boolean.TRUE)));
        assertThat(triggers).containsOnlyKeys("workflow_dispatch");
        var inputs = map(map(triggers.get("workflow_dispatch")).get("inputs"));
        assertThat(map(inputs.get("operation"))).containsEntry("default", "status");
        assertThat(map(workflow.get("permissions"))).containsOnlyKeys("contents").containsEntry("contents", "read");
        var job = map(map(workflow.get("jobs")).get("backup-operations"));
        assertThat(job).containsEntry("environment", "production");
        assertThat(job.get("if").toString()).contains("github.ref == 'refs/heads/main'",
            "inputs.operation == 'status'", "inputs.operation == 'install-and-verify'", "inputs.operation == 'upgrade-legacy'");
        var legacy = map(map(workflow.get("jobs")).get("legacy-backups"));
        assertThat(legacy.get("if").toString()).contains("inputs.operation == 'inventory'", "inputs.operation == 'encrypt'")
            .doesNotContain("install-and-verify", "upgrade-legacy", "status");
        assertThat(job.toString()).containsSubsequence("INSTALL-BACKUP", "upgrade-legacy)", "UPGRADE-LEGACY",
            "bootstrap-production-ssh",
            "python3 -I -B - inspect-host --schema $schema", "< scripts/scheduled-mysql-backup.py",
            "exit 0", "== install-and-verify || \"$OPERATION\" == upgrade-legacy", "sha256sum --check --status",
            "backup-operations.sh $OPERATION $schema")
            .doesNotContain("deploy-prod.sh", "BACKUP_ENCRYPTION_PASSWORD", "docker compose");
        String script = read(root.resolve("scripts/backup-operations.sh"));
        assertThat(script).containsSubsequence("status) inspect; exit", "root_required", "credential_permissions",
            "unknown_legacy_unit", "existing_unmanaged_unit", "systemd-analyze verify", "trap rollback_legacy EXIT",
            "systemctl stop repoguard-mysql-backup.timer", "incomplete_legacy_archive", "REPOGUARD_BACKUP_REHEARSAL=true",
            "check-release --schema", "mv -Tf", "systemctl enable --now");
    }

    private Path findRepositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.exists(current.resolve(".git"))
                && Files.isDirectory(current.resolve("repoguard-frontend"))) {
                return current;
            }
            current = current.getParent();
        }
        fail("Cannot locate repository root from " + Path.of("").toAbsolutePath());
        throw new IllegalStateException("unreachable");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> yaml(Path path) throws IOException {
        return (Map<String, Object>) new Yaml().load(read(path));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private List<String> stringList(Object value) {
        return (List<String>) value;
    }

    private String read(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8);
    }
}
