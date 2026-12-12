package com.cinema.email_service.services;

import com.cinema.dto.request.SendEmailRequest;
import com.cinema.messaging.BookingConfirmedEvent;

public interface EmailService {
    void sendEmail(SendEmailRequest request);

    void sendEmailAndWait(SendEmailRequest request);
    void sendBookingTicket(BookingConfirmedEvent event);
}
