package com.trustbridge.Features.Jobs.Service;

import com.trustbridge.Domain.Entities.Jobs;
import com.trustbridge.Domain.Entities.Milestones;
import com.trustbridge.Domain.Entities.PaymentRequest;
import com.trustbridge.Domain.Enums.JobStatus.jobStatus;
import com.trustbridge.Domain.Enums.MilestoneStatus;
import com.trustbridge.Domain.Enums.PaymentRequestStatus;
import com.trustbridge.Domain.Repositories.JobRepository;
import com.trustbridge.Domain.Repositories.MilestoneRepository;
import com.trustbridge.Domain.Repositories.PaymentRequestRepository;
import com.trustbridge.Features.Payments.Service.PaymentStateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * TRB-37: cancelling goes through the state machines, in the right order, and settles the money
 * consequence. The guards themselves are tested in JobGuardsTest and MilestoneMoneyGuardsTest;
 * here the state services are mocked so the test is about what gets cancelled, in what order,
 * and what happens to the job total.
 */
class JobCancellationServiceTest {

    private final UUID actorId = UUID.randomUUID();

    private JobRepository jobRepository;
    private MilestoneRepository milestoneRepository;
    private PaymentRequestRepository paymentRequestRepository;
    private JobStateService jobStateService;
    private MilestoneStateService milestoneStateService;
    private PaymentStateService paymentStateService;
    private JobCancellationService service;

    private Jobs job;
    private final List<Milestones> milestones = new ArrayList<>();
    private final Map<UUID, PaymentRequest> paymentByMilestone = new HashMap<>();

    @BeforeEach
    void setUp() {
        jobRepository = mock(JobRepository.class);
        milestoneRepository = mock(MilestoneRepository.class);
        paymentRequestRepository = mock(PaymentRequestRepository.class);
        jobStateService = mock(JobStateService.class);
        milestoneStateService = mock(MilestoneStateService.class);
        paymentStateService = mock(PaymentStateService.class);

        service = new JobCancellationService(jobRepository, milestoneRepository, paymentRequestRepository,
                jobStateService, milestoneStateService, paymentStateService);

        job = Jobs.builder().title("Website build").description("Build a website").currency("GBP")
                .totalAmount(new BigDecimal("1000.00")).status(jobStatus.AWAITING_PAYMENT).build();
        job.setId(UUID.randomUUID());
        milestones.clear();
        paymentByMilestone.clear();

        when(milestoneRepository.findAllByJobId(job.getId())).thenAnswer(inv -> List.copyOf(milestones));
        when(milestoneRepository.findById(any(UUID.class))).thenAnswer(inv -> milestones.stream()
                .filter(m -> m.getId().equals(inv.getArgument(0))).findFirst());
        when(paymentRequestRepository.findByMilestone(any(Milestones.class))).thenAnswer(inv ->
                Optional.ofNullable(paymentByMilestone.get(inv.<Milestones>getArgument(0).getId())));
    }

    // cancelJob

    @Test
    void cancelJob_cancelsTheJobFirst_thenEachUnstartedMilestone_inSequenceOrder() {
        Milestones second = milestone(2, "400.00", MilestoneStatus.LOCKED);
        Milestones first = milestone(1, "600.00", MilestoneStatus.AWAITING_PAYMENT);
        PaymentRequest pending = payment(first, PaymentRequestStatus.PENDING);

        service.cancelJob(job.getId(), actorId);

        InOrder order = inOrder(jobStateService, paymentStateService, milestoneStateService);
        order.verify(jobStateService).cancelJob(job.getId(), actorId);
        order.verify(paymentStateService).cancelPayment(pending.getId(), actorId);
        order.verify(milestoneStateService).cancelMilestone(first.getId(), actorId);
        order.verify(milestoneStateService).cancelMilestone(second.getId(), actorId);
    }

    @Test
    void cancelJob_keepsTheJobTotal_asTheRecordOfWhatWasOffered() {
        milestone(1, "600.00", MilestoneStatus.AWAITING_PAYMENT);
        milestone(2, "400.00", MilestoneStatus.LOCKED);

        service.cancelJob(job.getId(), actorId);

        assertThat(job.getTotalAmount()).isEqualByComparingTo("1000.00");
        verify(jobRepository, never()).save(any());
    }

    @Test
    void cancelJob_skipsMilestonesThatAreAlreadyCancelled() {
        Milestones done = milestone(1, "600.00", MilestoneStatus.CANCELLED);
        Milestones open = milestone(2, "400.00", MilestoneStatus.LOCKED);

        service.cancelJob(job.getId(), actorId);

        verify(milestoneStateService, never()).cancelMilestone(eq(done.getId()), any());
        verify(milestoneStateService).cancelMilestone(open.getId(), actorId);
    }

    @Test
    void cancelJob_onlyClosesPendingPaymentRequests() {
        Milestones first = milestone(1, "600.00", MilestoneStatus.AWAITING_PAYMENT);
        payment(first, PaymentRequestStatus.FAILED);

        service.cancelJob(job.getId(), actorId);

        verifyNoInteractions(paymentStateService);
        verify(milestoneStateService).cancelMilestone(first.getId(), actorId);
    }

    @Test
    void cancelJob_whenTheJobGuardRefuses_touchesNoMilestoneOrPayment() {
        milestone(1, "600.00", MilestoneStatus.AWAITING_PAYMENT);
        doThrow(new IllegalStateException("blocked")).when(jobStateService).cancelJob(job.getId(), actorId);

        assertThatThrownBy(() -> service.cancelJob(job.getId(), actorId)).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(milestoneStateService, paymentStateService);
    }

    // cancelMilestone (one milestone while the job carries on)

    @Test
    void cancelMilestone_takesItsAmountOffTheJobTotal_andClosesItsPendingPayment() {
        Milestones m = milestone(2, "400.00", MilestoneStatus.AWAITING_PAYMENT);
        PaymentRequest pending = payment(m, PaymentRequestStatus.PENDING);

        service.cancelMilestone(m.getId(), actorId);

        verify(paymentStateService).cancelPayment(pending.getId(), actorId);
        verify(milestoneStateService).cancelMilestone(m.getId(), actorId);
        assertThat(job.getTotalAmount()).isEqualByComparingTo("600.00");
        verify(jobRepository).save(job);
    }

    @Test
    void cancelMilestone_whenTheGuardRefuses_leavesTheTotalAlone() {
        Milestones m = milestone(2, "400.00", MilestoneStatus.AWAITING_PAYMENT);
        doThrow(new IllegalStateException("blocked")).when(milestoneStateService).cancelMilestone(m.getId(), actorId);

        assertThatThrownBy(() -> service.cancelMilestone(m.getId(), actorId)).isInstanceOf(IllegalStateException.class);

        assertThat(job.getTotalAmount()).isEqualByComparingTo("1000.00");
        verify(jobRepository, never()).save(any());
    }

    @Test
    void cancelMilestone_neverTakesTheTotalBelowZero() {
        job.setTotalAmount(new BigDecimal("100.00"));
        Milestones m = milestone(1, "400.00", MilestoneStatus.LOCKED);

        service.cancelMilestone(m.getId(), actorId);

        assertThat(job.getTotalAmount()).isEqualByComparingTo("0.00");
    }

    @Test
    void cancelMilestone_unknownMilestone_isRefused() {
        assertThatThrownBy(() -> service.cancelMilestone(UUID.randomUUID(), actorId))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(milestoneStateService, paymentStateService);
    }

    // helpers

    private Milestones milestone(int sequence, String amount, MilestoneStatus status) {
        Milestones m = Milestones.builder().job(job).title("Milestone " + sequence)
                .amount(new BigDecimal(amount)).sequenceOrder(sequence).status(status).build();
        m.setId(UUID.randomUUID());
        milestones.add(m);
        return m;
    }

    private PaymentRequest payment(Milestones milestone, PaymentRequestStatus status) {
        PaymentRequest request = PaymentRequest.builder().milestone(milestone).status(status).build();
        request.setId(UUID.randomUUID());
        paymentByMilestone.put(milestone.getId(), request);
        return request;
    }
}
