package kr.ac.pusan.pickle.llm.alert;

import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Schedules the account evaluator only when enabled explicitly. */
@Component
@ConditionalOnProperty(prefix = "pickle.llm.account-shortage-alerts", name = "enabled", havingValue = "true")
public class LlmAccountShortageJob {
    private final LlmAccountShortageService service;

    public LlmAccountShortageJob(LlmAccountShortageService service) {
        this.service = service;
    }

    @Recurring(id = "llm-account-shortage-alerts", cron = "*/5 * * * *", zoneId = "UTC")
    @Job(name = "LLM account allocation shortage evaluation", retries = 0)
    public void evaluate() { service.evaluate(); }
}
