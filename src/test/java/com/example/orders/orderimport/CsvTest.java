package com.example.orders.orderimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.orderimport.Csv.Row;
import java.util.List;
import org.junit.jupiter.api.Test;

class CsvTest {

  @Test
  void quotesSeparatorsAndLineBreaksInsideFields() {
    assertThat(Csv.read("a,\"b, \"\"c\"\"\nd\",e\r\nf,,\n", ',')).containsExactly(
        new Row(1, List.of("a", "b, \"c\"\nd", "e")), new Row(3, List.of("f", "", "")));
  }

  @Test
  void everyLineEnding() {
    for (String end : new String[] {"\n", "\r\n", "\r"}) {
      assertThat(Csv.read("a;b" + end + "c;d", ';')).containsExactly(new Row(1, List.of("a", "b")), new Row(2, List.of("c", "d")));
    }
  }

  @Test
  void theSeparatorIsTheOneTheHeaderUses() {
    assertThat(Csv.separator("a;b;c\n1,2,3,4,5")).isEqualTo(';');
    assertThat(Csv.separator("a,\"x;y;z\",c")).isEqualTo(',');
    assertThat(Csv.separator("a")).isEqualTo(',');
  }

  @Test
  void aQuoteThatIsNeverClosedIsReported() {
    assertThatThrownBy(() -> Csv.read("a\n\"b,c\nd", ',')).hasMessageContaining("line 2");
  }
}
