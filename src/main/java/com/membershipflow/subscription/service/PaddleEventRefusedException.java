package com.membershipflow.subscription.service;

import com.membershipflow.common.exception.BusinessException;
import com.membershipflow.common.exception.ErrorCode;
import lombok.Getter;

@Getter
class PaddleEventRefusedException extends BusinessException {

    private final String check;

    PaddleEventRefusedException(ErrorCode errorCode, String check) {
        super(errorCode);
        this.check = check;
    }
}
