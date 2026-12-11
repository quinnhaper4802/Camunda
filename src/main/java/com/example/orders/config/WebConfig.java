package com.example.orders.config;

import com.example.orders.activity.ActivityLog;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Writes every change made through the API to the change history (not in controller-only tests, which have no log). */
@Configuration
public class WebConfig implements WebMvcConfigurer {

  private final ObjectProvider<ActivityLog> activity;

  public WebConfig(ObjectProvider<ActivityLog> activity) {
    this.activity = activity;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    activity.ifAvailable(log -> registry.addInterceptor(log.interceptor()));
  }
}
