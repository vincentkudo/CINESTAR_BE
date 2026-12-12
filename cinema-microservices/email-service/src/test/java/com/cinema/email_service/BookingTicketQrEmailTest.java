package com.cinema.email_service;

import com.cinema.email_service.services.impl.EmailServiceImpl;
import com.cinema.messaging.BookingConfirmedEvent;
import com.cinema.messaging.BookingConfirmedEvent.TicketDetails;
import com.cinema.messaging.BookingConfirmedEvent.TicketQr;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BookingTicketQrEmailTest {
    @Test
    void attachesOneDecodableQrForTwoSeats() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(message);

        EmailServiceImpl service = new EmailServiceImpl(sender);
        ReflectionTestUtils.setField(service, "fromEmail", "tickets@example.test");
        ReflectionTestUtils.setField(service, "fromName", "CinemaStar");

        var startsAt = LocalDateTime.of(2026, 12, 12, 23, 30);
        var details = new TicketDetails("Phim thử", "Rạp thử", "Phòng 2", startsAt, startsAt.plusHours(2),
                List.of(new TicketQr("A3, A4", "a".repeat(32))));
        var event = new BookingConfirmedEvent(UUID.randomUUID(), UUID.randomUUID(), null, null,
                UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, 0, 0, "guest@example.test",
                LocalDateTime.now(), details);
        service.sendBookingTicket(event);
        verify(sender).send(message);

        message.saveChanges();
        assertTrue(readHtml(message).contains("Dự kiến kết thúc: 01:30 13/12/2026"));
        List<String> decoded = new ArrayList<>();
        decodeImages(message, decoded);
        assertEquals(List.of("a".repeat(32)), decoded);
    }

    private String readHtml(Part part) throws Exception {
        if (part.isMimeType("text/html")) return (String) part.getContent();
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            for (int i = 0; i < multipart.getCount(); i++) {
                String html = readHtml(multipart.getBodyPart(i));
                if (!html.isEmpty()) return html;
            }
        }
        return "";
    }

    private void decodeImages(Part part, List<String> decoded) throws Exception {
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            for (int i = 0; i < multipart.getCount(); i++) decodeImages(multipart.getBodyPart(i), decoded);
        } else if (part.isMimeType("image/png")) {
            try (var stream = part.getInputStream()) {
                var image = ImageIO.read(stream);
                int width = image.getWidth();
                int height = image.getHeight();
                var pixels = image.getRGB(0, 0, width, height, null, 0, width);
                var source = new RGBLuminanceSource(width, height, pixels);
                decoded.add(new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source))).getText());
            }
        }
    }
}
