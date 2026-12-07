package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class TablePurgeScheduler {
    private final TablePurgeJobRepository jobs;
    private final TablePurgeWorker worker;

    @Scheduled(fixedDelayString = "${dbrepo.purge.retryDelayMs:10000}")
    public void processDue() {
        for (UUID id : jobs.findDue(Instant.now(), PageRequest.of(0, 25))) {
            try {
                worker.advance(id);
            } catch (RuntimeException | TableNotFoundException e) {
                log.error("Unable to advance purge request for table {}", id, e);
            }
        }
    }
}
