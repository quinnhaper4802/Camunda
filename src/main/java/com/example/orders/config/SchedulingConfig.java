package com.example.orders.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on @Scheduled methods (the alert checks). What belongs to a process is a BPMN timer instead. */
@Configuration
@EnableScheduling
public class SchedulingConfig {}
