package com.example.orders.api;

import com.example.orders.search.QuickSearch;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** GET /search?q=: one box for every id, number, address and code. */
@Validated
@RestController
public class SearchController {

  private final QuickSearch search;

  public SearchController(QuickSearch search) {
    this.search = search;
  }

  @GetMapping("/search")
  public List<QuickSearch.Hit> find(@RequestParam @Size(max = 100) String q) {
    if (q.strip().length() < 2) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Type at least 2 characters.");
    }
    return search.find(q);
  }
}
