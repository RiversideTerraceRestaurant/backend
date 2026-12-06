package com.menumaestro.backend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.menumaestro.backend.util.Json;

import tools.jackson.databind.node.ObjectNode;

class RatingServiceTest {
  @Test
  void rowBecomesAdminRatingAndPushNotification() {
    ObjectNode row = Json.obj("id", 7, "phone", "+84900000004", "customer_name", "Minh", "booking_id", 12, "booking_code", "RTR-20261205-0412",
      "booking_date", "2026-12-05", "start_time", "19:00:00", "area", "TERRACE", "stars", 2, "reasons", List.of("hygiene", "bill"),
      "comment", "Sticky table", "wants_callback", true, "created_at", "2026-12-06T10:00:00Z");
    ObjectNode rating = RatingService.toRating(row);
    assertEquals("19:00", Json.str(rating, "startTime"));
    ObjectNode push = RatingService.notification(rating);
    assertEquals("⭐⭐ 2/5 · Minh · RTR-20261205-0412", Json.str(push, "title"));
    assertEquals("Wants a call from the manager. hygiene, bill. “Sticky table”", Json.str(push, "body"));
    assertEquals("/admin/ratings?ratingId=7", Json.str(push, "url"));
  }

  @Test
  void ratingIsDroppedQuietlyWithoutADatabase() {
    new RatingService(null, null, null).submit(new RatingService.Submission("84900000004", null, 4, List.of(), "", false));
  }
}
