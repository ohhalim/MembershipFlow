package com.membershipflow.watchlist.event;

public record PriceAlertTriggeredEvent(
        Long alertLogId,
        String email,
        Long courseId,
        String courseName,
        long triggeredPrice,
        long targetPrice,
        String sourceName) {
}
