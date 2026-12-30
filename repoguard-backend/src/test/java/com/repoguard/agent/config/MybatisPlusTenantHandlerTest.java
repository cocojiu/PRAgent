package com.repoguard.agent.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.repoguard.agent.tenancy.PlatformTenantScope;
import com.repoguard.agent.tenancy.TenantContext;
import com.repoguard.agent.tenancy.TenantProperties;
import net.sf.jsqlparser.expression.LongValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MybatisPlusTenantHandlerTest {

    private final TenantProperties properties = new TenantProperties();
    private final MybatisPlusConfig.TenantHandler handler =
        new MybatisPlusConfig.TenantHandler(properties);

    @Test
    void efficiencyCannotJoinOtherTenantsUsage() throws ReflectiveOperationException {
        properties.setEnabled(true);
        var method = com.repoguard.agent.mapper.DashboardMapper.class.getMethod("selectReviewUsage",
            java.time.LocalDate.class, java.time.LocalDate.class, java.time.LocalDate.class);
        var sql = String.join(" ", method.getAnnotation(org.apache.ibatis.annotations.Select.class).value())
            .replaceAll("#\\{[a-z]+}", "?");
        var interceptor = new com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor(handler);
        assertThatThrownBy(() -> interceptor.parserSingle(sql, null)).isInstanceOf(IllegalStateException.class);
        try (var _ = TenantContext.withTenant(37L)) {
            assertThat(interceptor.parserSingle(sql, null)).contains("t.tenant_id = 37", "u.tenant_id = 37",
                "c.tenant_id = t.tenant_id", "LIMIT 2001", "r.tenant_id = 37", "e.tenant_id = r.tenant_id")
                .containsSubsequence("EXISTS", "LIMIT 2001", "LEFT JOIN llm_usage_call u", "GROUP BY t.id");
        }
    }

    @AfterEach
    void contextsAreAlwaysCleared() {
        assertThat(TenantContext.currentTenantId()).isNull();
        assertThat(PlatformTenantScope.isActive()).isFalse();
    }

    @Test
    void disabledTenancyIgnoresTenantTables() {
        assertThat(handler.ignoreTable("review_task")).isTrue();
    }

    @Test
    void enabledTenancyFailsClosedWithoutTenantContext() {
        properties.setEnabled(true);

        assertThatThrownBy(() -> handler.ignoreTable("review_task")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(handler::getTenantId)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Tenant-scoped SQL requires an active tenant context");
    }

    @Test
    void explicitTenantInsertStillRequiresTrustedContext() {
        properties.setEnabled(true);
        var interceptor = new com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor(handler);
        assertThatThrownBy(() -> interceptor.parserMulti(
            "insert into review_task (tenant_id,id) values (1,9)", null))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("active tenant context");
        try (var _ = TenantContext.withTenant(1L)) {
            assertThat(interceptor.parserMulti("insert into review_task (tenant_id,id) values (1,9)", null))
                .contains("tenant_id");
        }
    }

    @Test
    void enabledTenancyStillIgnoresPlatformTables() {
        properties.setEnabled(true);

        assertThat(handler.ignoreTable("tenant_registry")).isTrue();
    }

    @Test
    void activeTenantProducesRequiredTenantPredicate() {
        properties.setEnabled(true);

        try (TenantContext.Scope _ = TenantContext.withTenant(23L)) {
            assertThat(handler.ignoreTable("`REVIEW_TASK`")).isFalse();
            assertThat(handler.getTenantId())
                .isInstanceOf(LongValue.class)
                .extracting(Object::toString)
                .isEqualTo("23");
        }
    }

    @Test
    void explicitPlatformScopeIsTheOnlyEnabledBypass() {
        properties.setEnabled(true);

        try (PlatformTenantScope _ = PlatformTenantScope.open("tenant_inventory")) {
            assertThat(handler.ignoreTable("review_task")).isTrue();
            assertThat(PlatformTenantScope.currentOperation()).isEqualTo("tenant_inventory");
        }
    }
}
