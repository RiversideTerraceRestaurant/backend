package com.menumaestro.backend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.config.AppConfig;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.node.ObjectNode;

class WhatsAppRatingTest {
  // No token: sends fail fast with 503, which is enough to follow the flow through the log.
  private final List<ObjectNode> log = new ArrayList<>();
  private final WhatsAppRating rating = new WhatsAppRating(
    new WhatsAppClient(new AppConfig.WhatsApp("", "", "", "", "v23.0", true)), log::add);

  private List<ObjectNode> ratings() { return log.stream().filter(event -> "rating".equals(Json.str(event, "direction"))).toList(); }

  @Test
  void fiveStarsJustSaysThanks() {
    rating.ask("84900000001", "en");
    assertTrue(rating.onChoice("84900000001", "rate:5", "⭐⭐⭐⭐⭐"));
    assertEquals(5, ratings().get(0).get("stars").asInt());
    assertTrue(Json.str(log.get(log.size() - 1), "text").startsWith("Thank you so much"));
  }

  @Test
  void lowScoresAskForASeriousReasonThenOfferTheManager() {
    rating.ask("84900000002", "en");
    rating.onChoice("84900000002", "rate:2", "⭐⭐");
    assertTrue(Json.str(log.get(log.size() - 1), "text").contains("[reasons for 2⭐]"));
    rating.onChoice("84900000002", "why:2:hygiene", "Hygiene or cleanliness");
    assertEquals("hygiene", Json.str(ratings().get(ratings().size() - 1), "reason"));
    assertTrue(Json.str(log.get(log.size() - 1), "text").contains("manager"));
    rating.onChoice("84900000002", "mgr:yes:2", "Yes, contact me");
    assertEquals("manager_contact_requested", Json.str(ratings().get(ratings().size() - 1), "reason"));
  }

  @Test
  void somethingElseKeepsTheNextTextAsFeedback() {
    rating.onChoice("84900000003", "why:3:other", "Something else");
    assertTrue(rating.onText("84900000003", "Music was too loud"));
    assertEquals("Music was too loud", Json.str(ratings().get(0), "text"));
    assertFalse(rating.onText("84900000003", "What time do you open?"));
  }

  @Test
  void ratingFormKeepsTheChipsForThatScoreAndTheCallBack() {
    rating.onForm("84900000004", "{\"stars\":\"2\",\"serious_2\":[\"hygiene\",\"bill\"],\"minor\":[\"wait\"],\"callback_2\":true,\"comment\":\"Sticky table\"}");
    ObjectNode result = ratings().get(0);
    assertEquals(2, result.get("stars").asInt());
    assertEquals("hygiene, bill", Json.str(result, "reason"));
    assertEquals("Wants a call from the manager. Sticky table", Json.str(result, "text"));
    assertTrue(Json.str(log.get(log.size() - 1), "text").startsWith("Our manager will contact you"));
  }

  @Test
  void fiveStarFormJustSaysThanks() {
    rating.onForm("84900000005", "{\"stars\":\"5\",\"comment\":\"\"}");
    assertEquals(5, ratings().get(0).get("stars").asInt());
    assertTrue(Json.str(log.get(log.size() - 1), "text").startsWith("Thank you so much"));
  }
}
