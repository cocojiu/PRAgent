package com.repoguard.agent.review;

import com.repoguard.agent.review.execution.ReviewAttemptStageDurations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class RuleBasedPullRequestReviewer {

    private final java.util.function.Supplier<Map<String, ReviewRuleSettings>> ruleSettings;
    private final List<ReviewRule> lineRules;
    private final List<PullRequestReviewRule> pullRequestRules;
    private final FindingPolicyResolver findingPolicyResolver;
    private final ReviewFindingFactory reviewFindingFactory;
    private final ReviewFindingSemanticDeduplicator findingDeduplicator;
    private final ServerRiskAggregator riskAggregator;
    private final DeclarativeRuleMatcher declarativeRuleMatcher;

    @Autowired
    public RuleBasedPullRequestReviewer(
        ReviewRuleProvider reviewRuleProvider,
        ReviewRuleRegistry reviewRuleRegistry,
        FindingPolicyResolver findingPolicyResolver,
        ReviewFindingFactory reviewFindingFactory,
        ReviewFindingSemanticDeduplicator findingDeduplicator,
        ServerRiskAggregator riskAggregator
    ) {
        this(
            reviewRuleProvider,
            reviewRuleRegistry,
            findingPolicyResolver,
            reviewFindingFactory,
            findingDeduplicator,
            riskAggregator,
            new DeclarativeRuleMatcher(new DeclarativeRulePolicy())
        );
    }

    public RuleBasedPullRequestReviewer(
        ReviewRuleProvider reviewRuleProvider,
        ReviewRuleRegistry reviewRuleRegistry,
        FindingPolicyResolver findingPolicyResolver,
        ReviewFindingFactory reviewFindingFactory,
        ReviewFindingSemanticDeduplicator findingDeduplicator,
        ServerRiskAggregator riskAggregator,
        DeclarativeRuleMatcher declarativeRuleMatcher
    ) {
        this(Objects.requireNonNull(reviewRuleProvider, "reviewRuleProvider")::getRulesById,
            reviewRuleRegistry, findingPolicyResolver, reviewFindingFactory, findingDeduplicator,
            riskAggregator, declarativeRuleMatcher);
    }

    RuleBasedPullRequestReviewer(
        java.util.function.Supplier<Map<String, ReviewRuleSettings>> ruleSettings,
        ReviewRuleRegistry reviewRuleRegistry,
        FindingPolicyResolver findingPolicyResolver,
        ReviewFindingFactory reviewFindingFactory,
        ReviewFindingSemanticDeduplicator findingDeduplicator,
        ServerRiskAggregator riskAggregator,
        DeclarativeRuleMatcher declarativeRuleMatcher
    ) {
        this.ruleSettings = Objects.requireNonNull(ruleSettings, "ruleSettings");
        ReviewRuleRegistry registry = Objects.requireNonNull(reviewRuleRegistry, "reviewRuleRegistry");
        this.lineRules = registry.lineRules();
        this.pullRequestRules = registry.pullRequestRules();
        this.findingPolicyResolver = Objects.requireNonNull(findingPolicyResolver, "findingPolicyResolver");
        this.reviewFindingFactory = Objects.requireNonNull(reviewFindingFactory, "reviewFindingFactory");
        this.findingDeduplicator = Objects.requireNonNull(findingDeduplicator, "findingDeduplicator");
        this.riskAggregator = Objects.requireNonNull(riskAggregator, "riskAggregator");
        this.declarativeRuleMatcher = Objects.requireNonNull(declarativeRuleMatcher, "declarativeRuleMatcher");
    }

    RuleBasedPullRequestReviewer(
        ReviewRuleProvider reviewRuleProvider,
        List<ReviewRule> lineRules,
        List<PullRequestReviewRule> pullRequestRules
    ) {
        this(
            reviewRuleProvider,
            new ReviewRuleRegistry(lineRules, pullRequestRules),
            new FindingPolicyResolver(),
            new ReviewFindingFactory(),
            new ReviewFindingSemanticDeduplicator(),
            new ServerRiskAggregator(),
            new DeclarativeRuleMatcher(new DeclarativeRulePolicy())
        );
    }

    public ReviewResult review(PullRequestDiff diff) {
        return review(diff, ReviewDeadline.unlimited());
    }

    public ReviewResult review(PullRequestDiff diff, ReviewDeadline deadline) {
        Map<String, ReviewRuleSettings> loadedRules = ruleSettings.get();
        return review(diff, deadline, loadedRules == null ? Map.of() : loadedRules);
    }

    /** Uses one immutable rule snapshot supplied by an isolated preflight run. */
    public ReviewResult review(PullRequestDiff diff, ReviewDeadline deadline, Map<String, ReviewRuleSettings> configuredRules) {
        return ReviewAttemptStageDurations.measure(ReviewAttemptStageDurations.Phase.RULES, () -> scan(diff, deadline, configuredRules));
    }

    private ReviewResult scan(PullRequestDiff diff, ReviewDeadline deadline, Map<String, ReviewRuleSettings> configuredRules) {
        List<RuleMatch> matches = new ArrayList<>();
        List<PullRequestChangedFile> files = diff.files() == null ? List.of() : diff.files();
        boolean budgetExhausted = false;
        for (PullRequestChangedFile file : files) {
            if (deadline.exhausted()) {
                budgetExhausted = true;
                break;
            }
            String patch = file.patch();
            if (patch == null || patch.isBlank()) {
                continue;
            }
            if (!scanPatch(file, configuredRules, matches, deadline)) {
                budgetExhausted = true;
                break;
            }
        }
        if (!budgetExhausted) {
            budgetExhausted = !scanPullRequestLevelRules(diff, configuredRules, matches, deadline);
        }
        List<ReviewFindingResult> findings = matches.stream()
            .map(match -> resolveFinding(match, configuredRules))
            .filter(Objects::nonNull)
            .toList();
        List<ReviewFindingResult> uniqueFindings = findingDeduplicator.deduplicate(findings);
        ReviewResult result = ReviewResult.completed(riskAggregator.aggregate(uniqueFindings), uniqueFindings);
        return budgetExhausted
            ? result.withIncompleteInput(
                ReviewBudgetExceededException.CATEGORY + ":rule_scan",
                "executionBudgetExceededStage=rule_scan"
            )
            : result;
    }

    private boolean scanPullRequestLevelRules(
        PullRequestDiff diff,
        Map<String, ReviewRuleSettings> configuredRules,
        List<RuleMatch> matches,
        ReviewDeadline deadline
    ) {
        for (PullRequestReviewRule rule : pullRequestRules) {
            if (deadline.exhausted()) {
                return false;
            }
            matches.addAll(rule.evaluate(diff, configuredRules));
        }
        return true;
    }

    private boolean scanPatch(
        PullRequestChangedFile file,
        Map<String, ReviewRuleSettings> configuredRules,
        List<RuleMatch> matches,
        ReviewDeadline deadline
    ) {
        String filePath = file.filename();
        Set<String> applicableRuleIds = ReviewRuleApplicability.applicableRuleIds(filePath, configuredRules);
        List<ReviewRule> applicableRules = lineRules.stream()
            .filter(rule -> applicableRuleIds.contains(rule.id()))
            .toList();
        List<ReviewRuleSettings> declarativeRules = applicableRuleIds.stream()
            .map(configuredRules::get)
            .filter(Objects::nonNull)
            .filter(ReviewRuleSettings::isDeclarative)
            .toList();
        if (applicableRules.isEmpty() && declarativeRules.isEmpty()) {
            return true;
        }
        String patch = file.patch();
        String[] lines = patch.split("\\R");
        int currentLine = 0;
        boolean hasAuthorizationGuard = patchHasAuthorizationGuard(lines);
        for (String line : lines) {
            if (deadline.exhausted()) {
                return false;
            }
            if (line.startsWith("@@")) {
                currentLine = parseNewFileStart(line);
                continue;
            }
            if (line.startsWith("+") && !line.startsWith("+++")) {
                String added = line.substring(1);
                evaluateLineRules(
                    filePath,
                    currentLine,
                    added,
                    configuredRules,
                    matches,
                    hasAuthorizationGuard,
                    file.context(),
                    patch,
                    applicableRuleIds,
                    applicableRules,
                    declarativeRules
                );
                currentLine++;
            } else if (!line.startsWith("-")) {
                currentLine++;
            }
        }
        return true;
    }

    private void evaluateLineRules(
        String filePath,
        int lineNumber,
        String line,
        Map<String, ReviewRuleSettings> configuredRules,
        List<RuleMatch> matches,
        boolean hasAuthorizationGuard,
        ChangedFileContext changedFileContext,
        String patch,
        Set<String> applicableRuleIds,
        List<ReviewRule> applicableRules,
        List<ReviewRuleSettings> declarativeRules
    ) {
        ReviewRuleLineContext context = new ReviewRuleLineContext(
            filePath,
            lineNumber,
            line,
            line.trim(),
            configuredRules,
            hasAuthorizationGuard,
            changedFileContext,
            patch,
            applicableRuleIds
        );
        for (ReviewRule rule : applicableRules) {
            rule.evaluate(context).ifPresent(matches::add);
        }
        for (ReviewRuleSettings rule : declarativeRules) {
            matches.addAll(declarativeRuleMatcher.matches(rule, filePath, lineNumber, line));
        }
    }

    private boolean patchHasAuthorizationGuard(String[] lines) {
        for (String line : lines) {
            if (!line.startsWith("-") && hasAuthorizationGuard(line.replaceFirst("^[+ ]", "").trim())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAuthorizationGuard(String trimmed) {
        return trimmed.contains("@RequireRole")
            || trimmed.contains("@RequirePermission")
            || trimmed.contains("@PreAuthorize")
            || trimmed.contains("@Secured")
            || trimmed.contains("@RolesAllowed");
    }

    private int parseNewFileStart(String hunkHeader) {
        int marker = hunkHeader.indexOf('+');
        if (marker < 0) {
            return 0;
        }
        int end = hunkHeader.indexOf(' ', marker);
        String range = (end < 0 ? hunkHeader.substring(marker + 1) : hunkHeader.substring(marker + 1, end)).trim();
        int comma = range.indexOf(',');
        String start = comma < 0 ? range : range.substring(0, comma);
        try {
            return Integer.parseInt(start);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private ReviewFindingResult resolveFinding(
        RuleMatch match,
        Map<String, ReviewRuleSettings> configuredRules
    ) {
        ReviewRuleSettings settings = configuredRules.get(match.ruleId());
        if (settings == null || settings.disabled()) {
            return null;
        }
        EffectiveFinding effectiveFinding = findingPolicyResolver.resolve(
            match,
            settings,
            EvidenceValidation.forRuleMatch(match)
        );
        return reviewFindingFactory.finding(effectiveFinding);
    }
}
