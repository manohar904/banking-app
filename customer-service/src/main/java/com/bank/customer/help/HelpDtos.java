package com.bank.customer.help;

import com.bank.customer.Customer;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** What the Help API takes and gives back. */
public final class HelpDtos {

    private HelpDtos() {
    }

    /** customerId: staff say who they are writing to; a customer leaves it out. */
    public record NewHelpRequest(
            @NotBlank @Size(max = 120) String subject,
            @NotBlank @Size(max = 2000) String message,
            Long customerId) {
    }

    public record HelpReply(@NotBlank @Size(max = 2000) String message) {
    }

    /**
     * customerName is only filled in for staff. unread: the other side wrote something the caller's side hasn't read.
     */
    public record HelpRequestSummary(
            Long id,
            Long customerId,
            String customerName,
            String subject,
            HelpStatus status,
            boolean openedByBank,
            boolean unread,
            Instant createdAt,
            Instant updatedAt) {

        static HelpRequestSummary from(HelpRequest request, Customer owner, boolean forBank) {
            return new HelpRequestSummary(request.getId(), request.getCustomerId(), nameOf(owner),
                    request.getSubject(), request.getStatus(), request.isOpenedByBank(), request.unreadFor(forBank),
                    request.getCreatedAt(), request.getUpdatedAt());
        }
    }

    public record HelpRequestDetail(
            Long id,
            Long customerId,
            String customerName,
            String subject,
            HelpStatus status,
            boolean openedByBank,
            Instant createdAt,
            Instant updatedAt,
            List<HelpMessageResponse> messages) {

        static HelpRequestDetail from(HelpRequest request, Customer owner, List<HelpMessage> messages) {
            return new HelpRequestDetail(request.getId(), request.getCustomerId(), nameOf(owner),
                    request.getSubject(), request.getStatus(), request.isOpenedByBank(), request.getCreatedAt(),
                    request.getUpdatedAt(), messages.stream().map(HelpMessageResponse::from).toList());
        }
    }

    /** Which member of staff wrote a message is kept, but not shown: customers hear from "the bank". */
    public record HelpMessageResponse(Long id, boolean fromBank, String body, Instant createdAt) {

        static HelpMessageResponse from(HelpMessage message) {
            return new HelpMessageResponse(message.getId(), message.isFromBank(), message.getBody(),
                    message.getCreatedAt());
        }
    }

    private static String nameOf(Customer owner) {
        return owner == null ? null : owner.getFirstName() + " " + owner.getLastName();
    }
}
