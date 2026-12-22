package com.membershipflow.watchlist.service;

import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

record AlertMailFailure(String summary, boolean permanent, boolean serverUnavailable) {

    private static final int MAX_CAUSE_DEPTH = 10;
    private static final Pattern SMTP_REPLY =
            Pattern.compile("^([245]\\d{2})(?:[ -]([245]\\.\\d{1,3}\\.\\d{1,3}))?(?:\\s|$)");

    static AlertMailFailure from(MailException exception) {
        Throwable cause = rootOf(exception);
        Matcher reply = SMTP_REPLY.matcher(String.valueOf(cause.getMessage()));
        String code = "";
        String status = "";
        if (reply.find()) {
            code = reply.group(1);
            status = reply.group(2) == null ? "" : reply.group(2);
        }
        String summary = String.join(" ", cause.getClass().getSimpleName(), code, status).trim();
        boolean permanent = cause instanceof SMTPAddressFailedException && status.startsWith("5.1.");
        boolean serverUnavailable = exception instanceof MailAuthenticationException
                || (exception instanceof MailSendException && exception.getCause() != null)
                || code.equals("421")
                || status.equals("5.4.5");
        return new AlertMailFailure(summary, permanent, serverUnavailable);
    }

    private static Throwable rootOf(MailException exception) {
        Throwable current = exception;
        if (exception instanceof MailSendException sendException
                && sendException.getMessageExceptions().length > 0) {
            current = sendException.getMessageExceptions()[0];
        }
        for (int depth = 0; depth < MAX_CAUSE_DEPTH && current.getCause() != null; depth++) {
            current = current.getCause();
        }
        return current;
    }
}
