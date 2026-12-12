package com.cinema.email_service.services.impl;

import com.cinema.dto.request.SendEmailRequest;
import com.cinema.exception.BusinessException;
import com.cinema.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import com.cinema.email_service.services.EmailService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import com.cinema.messaging.BookingConfirmedEvent;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.qrcode.QRCodeWriter;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.web.util.HtmlUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.time.format.DateTimeFormatter;

import org.springframework.scheduling.annotation.Async;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmailServiceImpl implements EmailService {
    private final JavaMailSender mailSender;
    @Value("${MAIL_USERNAME}")
    private String fromEmail;

    @Value("${MAIL_FROM_NAME}")
    private String fromName;

    @Override
    @Async
    public void sendEmail(SendEmailRequest request) {
        sendEmailAndWait(request);
    }

    @Override
    public void sendEmailAndWait(SendEmailRequest request) {
        MimeMessage message = mailSender.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, true);
            helper.setFrom(fromEmail, fromName); // ⚠ BẮT BUỘC PHẢI CÓ
            helper.setTo(request.getTo());
            helper.setSubject(request.getSubject());
            helper.setText("<h1>" + request.getHeader() + "</h1></br><p>" + request.getContent() + "</p>", true);
            mailSender.send(message);
        } catch (MessagingException | UnsupportedEncodingException e) {
            log.error("Failed to send email to {}: {}", request.getTo(), e.getMessage(), e);
            throw new BusinessException(ErrorCode.EMAIL_SEND_FAILED);
        }
    }

    @Override
    public void sendBookingTicket(BookingConfirmedEvent event) {
        MimeMessage message = mailSender.createMimeMessage();
        var details = event.ticketDetails();
        String reference = event.bookingId().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        StringBuilder body = new StringBuilder("<h1>Vé CinemaStar đã xác nhận</h1><p>Mã đặt vé: ")
                .append(reference).append("</p>");
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(fromEmail, fromName);
            helper.setTo(event.email());
            helper.setSubject("CinemaStar - Xác nhận đặt vé");
            if (details != null) {
                appendDetail(body, "Phim", details.filmTitle());
                appendDetail(body, "Rạp", details.cinemaName());
                appendDetail(body, "Phòng", details.hallName());
                var showtimeFormat = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");
                if (details.startsAt() != null) {
                    appendDetail(body, "Bắt đầu", details.startsAt().format(showtimeFormat));
                }
                if (details.endsAt() != null) {
                    appendDetail(body, "Dự kiến kết thúc", details.endsAt().format(showtimeFormat));
                }
                for (int i = 0; i < details.tickets().size(); i++) {
                    var ticket = details.tickets().get(i);
                    body.append("<p>Ghế ").append(HtmlUtils.htmlEscape(ticket.seatCode()))
                            .append("</p><img width=\"224\" height=\"224\" alt=\"Mã QR vé\" src=\"cid:ticket-")
                            .append(i).append("\">");
                }
            }
            helper.setText(body.toString(), true);
            if (details != null) {
                for (int i = 0; i < details.tickets().size(); i++) {
                    helper.addInline("ticket-" + i,
                            new ByteArrayResource(renderQr(details.tickets().get(i).token())), "image/png");
                }
            }
            mailSender.send(message);
        } catch (MessagingException | IOException | WriterException ex) {
            log.error("Failed to send booking ticket email for booking {}", event.bookingId(), ex);
            throw new BusinessException(ErrorCode.EMAIL_SEND_FAILED);
        }
    }

    private void appendDetail(StringBuilder body, String label, String value) {
        if (value != null && !value.isBlank()) {
            body.append("<p>").append(label).append(": ").append(HtmlUtils.htmlEscape(value)).append("</p>");
        }
    }

    private byte[] renderQr(String token) throws WriterException, IOException {
        var matrix = new QRCodeWriter().encode(token, BarcodeFormat.QR_CODE, 224, 224);
        var image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < matrix.getHeight(); y++) {
            for (int x = 0; x < matrix.getWidth(); x++) {
                image.setRGB(x, y, matrix.get(x, y) ? 0xff000000 : 0xffffffff);
            }
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }
}
