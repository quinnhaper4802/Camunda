package com.example.orders;

import io.camunda.client.annotation.Deployment;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Starts the Spring Boot app. On startup it:
 * 1. deploys the BPMN processes, DMN decision and form to Camunda (@Deployment), and
 * 2. registers every @JobWorker method, which then polls Camunda for jobs.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@Deployment(resources = {
    "classpath*:/camunda/*.bpmn",
    "classpath*:/camunda/*.dmn",
    "classpath*:/camunda/*.form"
})
public class OrderApplication {

  public static void main(String[] args) {
    SpringApplication.run(OrderApplication.class, args);
  }
}
