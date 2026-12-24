package cn.novel.yonren.infrastructure.adapter.repository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class StoryRepositoryPlanCausalityAttemptTest {
    @TempDir
    Path temp;

    @Test
    void attemptsAreRetainedBeforeCommitAndIsolatedByRunAndIdentity() throws Exception {
        Path story = Files.createDirectories(temp.resolve("20261116-story-0001"));
        Path run = Files.createDirectories(story.resolve("generation-records/run-job-current"));
        Path diagnosticDir = run.resolve("plan-causality-reviews");
        Files.writeString(run.resolve("chapter-plan.yml"), "original-plan");
        var repository = new StoryRepository();

        repository.recordPlanCausalityAttempt(story, "current", "attempt-1", "request", "request1");
        repository.recordPlanCausalityAttempt(story, "current", "attempt-1", "response", "invalid-response");
        repository.recordPlanCausalityAttempt(story, "current", "attempt-2", "request", "request2");
        repository.recordPlanCausalityAttempt(story, "current", "attempt-1", "diagnostics", "parse-error");

        assertEquals("request1", Files.readString(diagnosticDir.resolve("attempt-1-request.json")));
        assertEquals("invalid-response", Files.readString(diagnosticDir.resolve("attempt-1-response.json")));
        assertEquals("request2", Files.readString(diagnosticDir.resolve("attempt-2-request.json")));
        assertEquals("parse-error", Files.readString(diagnosticDir.resolve("attempt-1-diagnostics.json")));
        assertEquals("original-plan", Files.readString(run.resolve("chapter-plan.yml")));
        assertFalse(Files.exists(story.resolve("memory")));
    }

    @Test
    void earlyAndAnonymousAttemptsDoNotAllocateOrConflictWithNormalRuns() throws Exception {
        Path story = Files.createDirectories(temp.resolve("20261116-story-0001"));
        Path records = Files.createDirectories(story.resolve("generation-records"));
        var repository = new StoryRepository();
        repository.recordPlanCausalityAttempt(story, "pending", "early", "request", "request");
        repository.recordPlanCausalityAttempt(story, null, "anonymous", "request", "anonymous-request");
        assertFalse(Files.exists(records.resolve("run-job-pending")));
        Path run = repository.createRunDirectory(story, "pending");
        repository.recordPlanCausalityAttempt(story, "pending", "early", "response", "raw");
        repository.recordPlanCausalityAttempt(story, "pending", "second", "request", "second-request");
        assertEquals("raw", Files.readString(records.resolve("plan-causality-reviews/early-response.json")));
        assertEquals("anonymous-request", Files.readString(records.resolve("plan-causality-reviews/anonymous-request.json")));
        assertEquals("second-request", Files.readString(run.resolve("plan-causality-reviews/second-request.json")));
        assertThrows(IllegalArgumentException.class, () -> repository.recordPlanCausalityAttempt(
                story, "../escape", "bad", "request", "bad"));
    }
}
