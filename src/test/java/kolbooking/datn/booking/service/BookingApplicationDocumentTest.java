package kolbooking.datn.booking.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Unit tests for {@link BookingService#extractApplicationDocumentUrl(String)}. */
class BookingApplicationDocumentTest {

    @Test
    void extractsUrlFromMessageWithNote() {
        String message = "Tài liệu đính kèm: /uploads/2026/07/portfolio.pdf\n\nLời nhắn: Xin chào brand";
        assertEquals("/uploads/2026/07/portfolio.pdf",
                BookingService.extractApplicationDocumentUrl(message));
    }

    @Test
    void extractsUrlWhenNoNotePresent() {
        String message = "Tài liệu đính kèm: /uploads/deck.pptx";
        assertEquals("/uploads/deck.pptx",
                BookingService.extractApplicationDocumentUrl(message));
    }

    @Test
    void returnsNullForLegacyMessageWithoutAttachmentLine() {
        assertNull(BookingService.extractApplicationDocumentUrl("Chỉ là lời nhắn thường, không có tài liệu."));
    }

    @Test
    void returnsNullForBlankOrNullMessage() {
        assertNull(BookingService.extractApplicationDocumentUrl(null));
        assertNull(BookingService.extractApplicationDocumentUrl("   "));
    }

    @Test
    void returnsNullWhenPrefixHasNoUrl() {
        assertNull(BookingService.extractApplicationDocumentUrl("Tài liệu đính kèm:   "));
    }
}
