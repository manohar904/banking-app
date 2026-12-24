package com.bank.account;

import com.bank.account.card.CardLimitExceededException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errors only accounts can have. The rest are in GlobalExceptionHandler. */
@RestControllerAdvice
class AccountExceptionHandler {

    @ExceptionHandler(InsufficientFundsException.class)
    ProblemDetail handleInsufficientFunds(InsufficientFundsException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
    }

    @ExceptionHandler(CardLimitExceededException.class)
    ProblemDetail handleCardLimit(CardLimitExceededException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
    }

    @ExceptionHandler(com.bank.account.card.CardPurchaseRefusedException.class)
    ProblemDetail handleCardPurchaseRefused(com.bank.account.card.CardPurchaseRefusedException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
        problem.setProperty("refusedByControls", true);
        return problem;
    }

    @ExceptionHandler(TransferLimitExceededException.class)
    ProblemDetail handleTransferLimit(TransferLimitExceededException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
    }

    /** Nothing was sent: the page asks for the emailed code and sends the transfer again with it. */
    @ExceptionHandler(TransferCodeRequiredException.class)
    ProblemDetail handleCodeRequired(TransferCodeRequiredException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.PRECONDITION_REQUIRED, ex.getMessage());
        problem.setProperty("codeRequired", true);
        problem.setProperty("confirmationId", ex.confirmationId().toString());
        problem.setProperty("sentTo", ex.sentTo());
        problem.setProperty("minutes", ex.minutes());
        return problem;
    }

    /** Two requests changed the same account at once. The losing request was rolled back. */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ProblemDetail handleOptimisticLock(OptimisticLockingFailureException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "The account was changed by another request. Nothing was applied; please retry.");
    }
}
