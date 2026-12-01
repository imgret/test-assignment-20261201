package com.example.homework.notification.sender;

import com.example.homework.notification.DeliveryException;
import com.example.homework.notification.NotificationType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class EmailSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(EmailSender.class);

    @Override
    public NotificationType type() {
        return NotificationType.EMAIL;
    }

    @Override
    public void send(String target, String payload) {
        if (target.contains("error")) {
            throw new DeliveryException("SMTP Timeout");
        }
        log.info("Simulated EMAIL delivery completed");
    }
}
