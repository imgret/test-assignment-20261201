package com.example.homework.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class PushSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(PushSender.class);

    @Override
    public Type type() {
        return Type.PUSH;
    }

    @Override
    public void send(String target, String payload) {
        log.info("Simulated PUSH delivery completed");
    }
}
