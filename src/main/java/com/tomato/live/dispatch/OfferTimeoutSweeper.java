package com.tomato.live.dispatch;

import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.repositories.DispatchOfferRepository;
import com.tomato.live.domain.repositories.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Component
public class OfferTimeoutSweeper {

    private static final Logger log = LoggerFactory.getLogger(OfferTimeoutSweeper.class);

    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final DispatchQueue dispatchQueue;

    public OfferTimeoutSweeper(DispatchOfferRepository offerRepository,
                               OrderRepository orderRepository,
                               DispatchQueue dispatchQueue) {
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.dispatchQueue = dispatchQueue;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.sweeper-interval-ms:1000}")
    @Transactional
    public void sweepExpiredOffers() {
        Instant now = Instant.now();
        List<DispatchOffer> expired = offerRepository.findByStatusAndExpiresAtLessThanEqual(OfferStatus.PENDING, now);
        if (expired.isEmpty()) {
            return;
        }
        int reEnqueued = 0;
        for (DispatchOffer offer : expired) {
            int updated = offerRepository.markExpiredIfPending(offer.getId(), now);
            if (updated == 0) {
                continue;
            }
            Order order = orderRepository.findById(offer.getOrderId()).orElse(null);
            if (order != null && order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                order.setDelayReason("OFFER_TIMEOUT_RETRY");
                orderRepository.save(order);
                dispatchQueue.enqueue(new DispatchTask(order.getId(), order.getDispatchAttempts() + 1, now));
                reEnqueued++;
            }
        }
        if (reEnqueued > 0) {
            log.info("Expired {} timed-out offer(s); re-enqueued {} order(s) for next rider", expired.size(), reEnqueued);
        }
    }
}
