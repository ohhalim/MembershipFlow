package com.membershipflow.watchlist.dto;

import com.membershipflow.watchlist.event.PriceAlertTriggeredEvent;

public record ClaimedAlertMail(Long outboxId, int attempt, PriceAlertTriggeredEvent content) {
}
