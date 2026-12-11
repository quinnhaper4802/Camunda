package com.example.orders.alerts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import com.example.orders.alerts.Alerts.Alert;
import com.example.orders.alerts.Alerts.Overview;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

@DataJpaTest
@Import(Alerts.class)
class AlertsTest {

  @Autowired private Alerts alerts;
  @MockitoBean private AlertValues values;

  @BeforeEach
  void quiet() {
    doReturn(0L).when(values).value(any());
  }

  private void incidents(long value) {
    doReturn(value).when(values).value(AlertRule.OPEN_INCIDENTS);
    alerts.check();
  }

  @Test
  void oneAlertFromAboveTheLimitUntilItComesBack() {
    incidents(10);
    assertThat(alerts.overview().active()).as("at the limit is fine").isEmpty();
    incidents(12);
    incidents(30);
    incidents(11);
    Alert alert = alerts.overview().active().get(0);
    assertThat(alerts.overview().active()).hasSize(1);
    assertThat(alert).extracting(Alert::value, Alert::peak, Alert::limit).containsExactly(11L, 30L, 10L);
    incidents(3);
    Overview o = alerts.overview();
    assertThat(o.active()).isEmpty();
    assertThat(o.ended()).singleElement().extracting(Alert::alertId, Alert::peak).containsExactly(alert.alertId(), 30L);
    incidents(12);
    assertThat(alerts.overview().active()).singleElement().extracting(Alert::alertId).isNotEqualTo(alert.alertId());
  }

  @Test
  void aValueThatCannotBeReadChangesNothing() {
    incidents(12);
    doThrow(new IllegalStateException("Camunda is away")).when(values).value(AlertRule.OPEN_INCIDENTS);
    alerts.check();
    Overview o = alerts.overview();
    assertThat(o.active()).hasSize(1);
    assertThat(o.rules()).filteredOn(r -> r.rule() == AlertRule.OPEN_INCIDENTS).singleElement()
        .extracting(Alerts.Rule::value, Alerts.Rule::problem).containsExactly(null, "Camunda is away");
  }

  @Test
  void changingALimitCountsAtOnce() {
    incidents(12);
    assertThat(alerts.set(AlertRule.OPEN_INCIDENTS, 20, true, "api").active()).isEmpty();
    assertThat(alerts.overview().ended().get(0).endedBecause()).isEqualTo("The limit was changed");
    assertThat(alerts.set(AlertRule.OPEN_INCIDENTS, 5, true, "api").active()).hasSize(1);
    assertThat(alerts.set(AlertRule.OPEN_INCIDENTS, 5, false, "api").active()).isEmpty();
    incidents(99);
    assertThat(alerts.overview().active()).as("turned off").isEmpty();
  }

  @Test
  void aSeenAlertStaysButIsNotNew() {
    incidents(12);
    assertThat(alerts.unseen()).isEqualTo(1);
    String id = alerts.overview().active().get(0).alertId();
    assertThat(alerts.seen(id, "anna").seenBy()).isEqualTo("anna");
    assertThat(alerts.seen(id, "bob").seenBy()).as("the first one counts").isEqualTo("anna");
    assertThat(alerts.unseen()).isZero();
    assertThat(alerts.overview().active()).hasSize(1);
    assertThatThrownBy(() -> alerts.seen("ALERT-NOPE", "anna")).isInstanceOf(ResponseStatusException.class);
  }
}
