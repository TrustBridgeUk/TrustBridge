package com.trustbridge.Features.Jobs.Service;

import com.trustbridge.Domain.Entities.Jobs;
import com.trustbridge.Domain.Entities.Milestones;
import com.trustbridge.Domain.Enums.MilestoneStatus;
import com.trustbridge.Domain.Enums.PaymentRequestStatus;
import com.trustbridge.Domain.Repositories.JobRepository;
import com.trustbridge.Domain.Repositories.MilestoneRepository;
import com.trustbridge.Domain.Repositories.PaymentRequestRepository;
import com.trustbridge.Features.Payments.Service.PaymentStateService;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * Cancels jobs and milestones before any money is held, entirely through the state machines.
 *
 * Cancellation rules (TRB-37):
 *  - DRAFT, PENDING_ACCEPTANCE, AWAITING_PAYMENT: either party on the job may cancel. Nothing
 *    has been collected, so nothing is refunded. Every unfunded milestone is cancelled and its
 *    pending payment request closed, so the client cannot still pay it.
 *  - IN_PROGRESS onward: not handled here. Money in escrow is settled through a dispute and the
 *    rest needs both parties to agree (follow-up issue). The CANCEL_JOB guard refuses it.
 *
 * Each method runs in one transaction: if any state machine refuses a step, nothing is saved.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobCancellationService {

    private static final Set<MilestoneStatus> CANCELLABLE_MILESTONE_STATES =
            EnumSet.of(MilestoneStatus.LOCKED, MilestoneStatus.AWAITING_PAYMENT);

    private final JobRepository jobRepository;
    private final MilestoneRepository milestoneRepository;
    private final PaymentRequestRepository paymentRequestRepository;
    private final JobStateService jobStateService;
    private final MilestoneStateService milestoneStateService;
    private final PaymentStateService paymentStateService;

    /**
     * Cancels the whole job and every milestone that has not started. The job total is kept as
     * the record of what was offered.
     *
     * @param actorId from CurrentActorResolver, i.e. the authenticated request
     * @throws IllegalStateException if a guard refuses (not on the job, or money is held)
     */
    @Transactional
    public void cancelJob(UUID jobId, UUID actorId) {
        jobStateService.cancelJob(jobId, actorId);

        milestoneRepository.findAllByJobId(jobId).stream()
                .filter(m -> CANCELLABLE_MILESTONE_STATES.contains(m.getStatus()))
                .sorted(Comparator.comparing(Milestones::getSequenceOrder, Comparator.nullsLast(Comparator.naturalOrder())))
                .forEach(m -> closeMilestone(m, actorId));

        log.info("Job {} cancelled by {}", jobId, actorId);
    }

    /**
     * Cancels one milestone that has not been paid for, while the job carries on. Nothing was
     * collected, so its amount comes off the job total and its pending payment request is closed.
     *
     * Not exposed to users yet: changing an agreed job needs both parties to agree, which is
     * the follow-up issue's request-and-confirm flow. That flow should call this once agreed.
     *
     * @param actorId from CurrentActorResolver, i.e. the authenticated request
     * @throws IllegalStateException if a guard refuses (not on the job, or money has arrived)
     */
    @Transactional
    public void cancelMilestone(UUID milestoneId, UUID actorId) {
        Milestones milestone = milestoneRepository.findById(milestoneId)
                .orElseThrow(() -> new IllegalArgumentException("Milestone not found: " + milestoneId));

        closeMilestone(milestone, actorId);

        Jobs job = milestone.getJob();
        BigDecimal amount = milestone.getAmount() == null ? BigDecimal.ZERO : milestone.getAmount();
        BigDecimal total = job.getTotalAmount() == null ? BigDecimal.ZERO : job.getTotalAmount();
        job.setTotalAmount(total.subtract(amount).max(BigDecimal.ZERO));
        jobRepository.save(job);

        log.info("Milestone {} cancelled by {}; job {} total reduced by {}", milestoneId, actorId, job.getId(), amount);
    }

    /** Closes the milestone's pending payment request, if any, then cancels the milestone. */
    private void closeMilestone(Milestones milestone, UUID actorId) {
        paymentRequestRepository.findByMilestone(milestone)
                .filter(request -> request.getStatus() == PaymentRequestStatus.PENDING)
                .ifPresent(request -> paymentStateService.cancelPayment(request.getId(), actorId));

        milestoneStateService.cancelMilestone(milestone.getId(), actorId);
    }
}
