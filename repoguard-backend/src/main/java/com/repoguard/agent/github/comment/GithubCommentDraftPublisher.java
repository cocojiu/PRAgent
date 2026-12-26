package com.repoguard.agent.github.comment;

import com.repoguard.agent.dto.GithubCommentPublishItem;
import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.github.GithubPullRequestClient;
import com.repoguard.agent.github.GithubPublicationIntent;
import com.repoguard.agent.github.GithubReviewCommentDraft;
import com.repoguard.agent.github.GithubReviewCommentResult;
import com.repoguard.agent.github.GithubWritebackFailureClassifier;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class GithubCommentDraftPublisher {
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final GithubPullRequestClient client;
    private final GithubWritebackFailureClassifier classifier;
    private final GithubPublicationProtocol protocol;
    public GithubCommentDraftPublisher(GithubPullRequestClient client, GithubPublicationProtocol protocol,
        GithubWritebackFailureClassifier classifier) {
        this.client = client; this.classifier = classifier; this.protocol = protocol;
    }
    public List<GithubCommentPublishItem> publish(ReviewTask task, List<GithubReviewCommentDraft> drafts) {
        if (drafts.isEmpty()) return List.of();
        var claims = protocol.claim(task, drafts);
        var results = publishGranted(task, claims);
        List<GithubCommentPublishItem> items = new ArrayList<>(claims.size());
        for (var claim : claims) {
            var draft = claim.draft();
            var publication = claim.publication();
            if (claim.granted()) {
                var result = results.get(draft.findingId());
                if (result == null) {
                    result = new GithubReviewCommentResult(draft.findingId(), draft.path(), draft.line(),
                        draft.targetType(), false, "outcome_unknown", "GitHub 回写结果待核验，已阻止再次发布。", null, null);
                }
                publication = protocol.finish(claim, result);
            }
            String status = GithubPublicationIntent.status(publication.getStatus(), publication.getMessage());
            String message = GithubPublicationIntent.displayMessage(publication.getMessage());
            var failure = classifier.classify(status, publication.getSuccess(), message);
            items.add(new GithubCommentPublishItem(draft.findingId(), draft.path(), draft.line(), publication.getTargetType(),
                publication.getSuccess(), status, message, failure.category(), failure.reason(),
                failure.suggestion(), publication.getGithubUrl(), publication.getGithubCommentId(), publication.getPublishedAt() == null
                    ? null : publication.getPublishedAt().format(DATE_TIME_FORMATTER)));
        }
        return List.copyOf(items);
    }

    private Map<Long, GithubReviewCommentResult> publishGranted(
        ReviewTask task, List<GithubPublicationProtocol.Claim> claims
    ) {
        var drafts = claims.stream().filter(GithubPublicationProtocol.Claim::granted)
            .map(GithubPublicationProtocol.Claim::markedDraft).toList();
        // The PR summary has a null finding ID. Preserve the first response for duplicate IDs.
        Map<Long, GithubReviewCommentResult> indexed = new HashMap<>();
        if (drafts.isEmpty()) return indexed;
        List<GithubReviewCommentResult> results;
        try {
            results = client.publishPullRequestComments(task, drafts);
        } catch (RuntimeException failure) {
            // A POST may already have succeeded. Missing outcomes must be verified before a retry.
            return indexed;
        }
        for (var result : results) {
            indexed.putIfAbsent(result.findingId(), result);
        }
        return indexed;
    }
}
