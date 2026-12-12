package de.tum.cit.aet.artemis.quiz.benchmarkfixture;

import org.springframework.scheduling.annotation.Scheduled;

/**
 * Stands in for an Artemis service in {@code JdbcActivityRecorderTest}: the recorder names the outermost Artemis frame outside the benchmark
 * package as the origin of background work, and marks it as periodic if that method is {@code @Scheduled}. Not a Spring bean; nothing schedules it.
 */
public class ScheduledJobFixture {

    private final Runnable work;

    public ScheduledJobFixture(Runnable work) {
        this.work = work;
    }

    /**
     * A periodic job.
     */
    @Scheduled(fixedRate = 60_000)
    public void runPeriodic() {
        work.run();
    }

    /**
     * Work that a request hands to another thread.
     */
    public void runOnce() {
        work.run();
    }
}
