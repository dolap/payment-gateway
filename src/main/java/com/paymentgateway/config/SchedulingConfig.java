package com.paymentgateway.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Enables {@code @Scheduled}: the outbox relay and the webhook replayer. */
@Configuration
@EnableScheduling
class SchedulingConfig {}
