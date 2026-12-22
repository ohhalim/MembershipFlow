package com.membershipflow.common.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    INVALID_REQUEST(HttpStatus.BAD_REQUEST,       "INVALID_REQUEST",        "요청 형식이 올바르지 않습니다."),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND,       "RESOURCE_NOT_FOUND",     "요청한 주소를 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED",  "지원하지 않는 요청 방식입니다."),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED,          "UNAUTHORIZED",           "인증이 필요합니다."),
    FORBIDDEN(HttpStatus.FORBIDDEN,                "FORBIDDEN",              "권한이 없습니다."),

    MEMBER_NOT_FOUND(HttpStatus.NOT_FOUND,         "MEMBER_NOT_FOUND",       "회원을 찾을 수 없습니다."),
    COURSE_NOT_FOUND(HttpStatus.NOT_FOUND,         "COURSE_NOT_FOUND",       "해당 종목을 찾을 수 없습니다."),
    WATCHLIST_NOT_FOUND(HttpStatus.NOT_FOUND,      "WATCHLIST_NOT_FOUND",    "관심 종목을 찾을 수 없습니다."),
    WATCHLIST_ALREADY_EXISTS(HttpStatus.CONFLICT,  "WATCHLIST_ALREADY_EXISTS","이미 관심 등록한 종목입니다."),
    WATCHLIST_LIMIT_EXCEEDED(HttpStatus.FORBIDDEN, "WATCHLIST_LIMIT_EXCEEDED","비구독자 찜 한도를 초과했습니다."),
    COUPON_LIMIT_REACHED(HttpStatus.CONFLICT,      "COUPON_LIMIT_REACHED",   "이번 이벤트 할인권을 모두 받았어요."),
    ATTENDANCE_EVENT_NOT_IN_PERIOD(HttpStatus.BAD_REQUEST, "ATTENDANCE_EVENT_NOT_IN_PERIOD", "출석 이벤트 기간이 아니에요."),

    SUBSCRIPTION_NOT_FOUND(HttpStatus.NOT_FOUND,        "SUBSCRIPTION_NOT_FOUND",       "구독 정보를 찾을 수 없습니다."),
    SUBSCRIPTION_ALREADY_EXISTS(HttpStatus.CONFLICT,    "SUBSCRIPTION_ALREADY_EXISTS",  "이미 구독 중입니다."),
    SUBSCRIPTION_CANCEL_REQUIRED(HttpStatus.CONFLICT,   "SUBSCRIPTION_CANCEL_REQUIRED", "결제가 완료되지 않았거나 일시정지된 기존 구독이 있습니다. 기존 구독을 해지한 뒤 다시 시도해 주세요."),
    WITHDRAWAL_SUBSCRIPTION_ACTIVE(HttpStatus.CONFLICT, "WITHDRAWAL_SUBSCRIPTION_ACTIVE", "구독을 먼저 해지한 뒤 탈퇴해 주세요."),
    PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT,            "PAYMENT_IN_PROGRESS",          "이미 진행 중인 결제가 있습니다."),
    SUBSCRIPTION_REQUIRED(HttpStatus.FORBIDDEN,         "SUBSCRIPTION_REQUIRED",        "구독이 필요한 기능입니다."),
    BILLING_KEY_ISSUE_FAILED(HttpStatus.BAD_GATEWAY,    "BILLING_KEY_ISSUE_FAILED",     "빌링 키 발급에 실패했습니다."),
    PAYMENT_FAILED_ERROR(HttpStatus.PAYMENT_REQUIRED,   "PAYMENT_FAILED",               "결제에 실패했습니다."),
    PAYMENT_STATUS_CHECK_FAILED(HttpStatus.BAD_GATEWAY, "PAYMENT_STATUS_CHECK_FAILED",  "결제 승인 상태 확인에 실패했습니다."),
    INVALID_WEBHOOK_SIGNATURE(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "웹훅 서명이 올바르지 않습니다."),
    PAYMENT_DATA_MISMATCH(HttpStatus.BAD_REQUEST, "PAYMENT_DATA_MISMATCH", "결제 정보가 요청 정보와 일치하지 않습니다."),
    PAYMENT_WEBHOOK_RETRY_REQUIRED(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_WEBHOOK_RETRY_REQUIRED", "결제 상태 동기화를 재시도해야 합니다."),
    PAYMENT_TEMPORARILY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_TEMPORARILY_UNAVAILABLE", "결제 서비스 연결이 원활하지 않습니다. 잠시 후 다시 시도해 주세요."),

    COLLECT_IN_PROGRESS(HttpStatus.CONFLICT,       "COLLECT_IN_PROGRESS",    "이미 진행 중인 수집이 있습니다."),

    INVALID_PRICE_RANGE(HttpStatus.BAD_REQUEST,    "INVALID_PRICE_RANGE",    "유효하지 않은 가격 범위입니다."),
    INVALID_DATE_RANGE(HttpStatus.BAD_REQUEST,      "INVALID_DATE_RANGE",     "유효하지 않은 날짜 범위입니다."),

    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",       "서버 내부 오류가 발생했습니다.");

    private final HttpStatus status;
    private final String code;
    private final String message;
}
