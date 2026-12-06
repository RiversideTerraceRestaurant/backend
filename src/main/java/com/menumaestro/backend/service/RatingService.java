package com.menumaestro.backend.service;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.client.supabase.PostgrestResult;
import com.menumaestro.backend.client.supabase.SupabaseClient;
import com.menumaestro.backend.exception.ApiException;
import com.menumaestro.backend.util.Async;
import com.menumaestro.backend.util.Js;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Guest ratings from the WhatsApp rating form. Each rating is linked to the guest's most recent booking
 * (by phone, on or before today), stored in `ratings`, and announced to admins' devices with a push.
 */
public class RatingService {
  private static final Logger log = LoggerFactory.getLogger(RatingService.class);
  private static final List<String> NOT_HELD = List.of("REJECTED", "CANCELLED");

  /** A submitted rating form. */
  public record Submission(String phone, String name, int stars, List<String> reasons, String comment, boolean wantsCallback) {}

  private final SupabaseClient db;
  private final ReservationService reservations;
  private final PushService push;

  public RatingService(SupabaseClient db, ReservationService reservations, PushService push) {
    this.db = db;
    this.reservations = reservations;
    this.push = push;
  }

  private SupabaseClient requireDb() {
    if (db == null) throw new ApiException(503, "Ratings are not configured. Set SUPABASE_SERVICE_ROLE_KEY on the server.");
    return db;
  }

  private static JsonNode unwrap(PostgrestResult result) {
    if (result.failed()) throw new ApiException(502, "Database request failed. Please try again.");
    return result.data();
  }

  /** The guest's latest booking on or before today (else their next one), matched on the last 9 digits of the phone. */
  JsonNode bookingFor(String phone) {
    String digits = WhatsAppClient.internationalPhone(phone);
    if (digits.length() < 9) return null;
    String tail = digits.substring(digits.length() - 9);
    String today = ReservationRules.restaurantNow(reservations.timeZone(), reservations.now()).date();
    String columns = "id, booking_code, booking_date, start_time, area, customer_name, status";
    JsonNode past = unwrap(requireDb().from("bookings").select(columns).ilike("customer_phone", "*" + tail)
      .lte("booking_date", today).order("booking_date", false).order("start_time", false).limit(10).execute());
    for (JsonNode row : Json.list(past)) if (!NOT_HELD.contains(Json.str(row, "status", ""))) return row;
    JsonNode next = unwrap(requireDb().from("bookings").select(columns).ilike("customer_phone", "*" + tail)
      .order("booking_date").order("start_time").limit(1).execute());
    return Json.list(next).isEmpty() ? null : Json.list(next).get(0);
  }

  /** Stores a rating and pushes it to admins; failures are logged, never thrown at the webhook. */
  public void submit(Submission rating) {
    if (db == null) return;
    try {
      JsonNode booking = bookingFor(rating.phone());
      ArrayNode reasons = Json.arr();
      for (String reason : rating.reasons()) reasons.add(reason);
      String name = booking != null && Json.str(booking, "customer_name") != null ? Json.str(booking, "customer_name") : rating.name();
      ObjectNode row = Json.obj("phone", "+" + WhatsAppClient.internationalPhone(rating.phone()), "customer_name", name == null ? null : Js.slice(name, 200),
        "booking_id", booking == null ? null : booking.get("id"), "booking_code", booking == null ? null : booking.get("booking_code"),
        "booking_date", booking == null ? null : booking.get("booking_date"), "start_time", booking == null ? null : booking.get("start_time"),
        "area", booking == null ? null : booking.get("area"), "stars", rating.stars(), "reasons", reasons,
        "comment", rating.comment() == null || rating.comment().isBlank() ? null : Js.slice(rating.comment().trim(), 2000),
        "wants_callback", rating.wantsCallback());
      JsonNode saved = unwrap(requireDb().from("ratings").insert(row).select().single().execute());
      if (push.configured()) Async.EXECUTOR.submit(() -> push.broadcast(notification(toRating(saved))));
    } catch (RuntimeException error) {
      log.warn(Json.stringify(Json.obj("event", "rating.save_failed", "error", error.getMessage())));
    }
  }

  static ObjectNode notification(ObjectNode rating) {
    int stars = rating.get("stars").asInt();
    String who = Json.str(rating, "customerName", Json.str(rating, "phone", "Guest"));
    String code = Json.str(rating, "bookingCode");
    StringBuilder body = new StringBuilder();
    if (Json.bool(rating, "wantsCallback")) body.append("Wants a call from the manager. ");
    List<String> reasons = Json.list(rating.get("reasons")).stream().map(Json::jsString).toList();
    if (!reasons.isEmpty()) body.append(String.join(", ", reasons)).append(". ");
    String comment = Json.str(rating, "comment");
    if (comment != null) body.append("“").append(Js.slice(comment, 120)).append("”");
    if (body.isEmpty()) body.append(stars == 5 ? "Loved the visit." : "No comment.");
    String id = Json.jsString(rating.get("id"));
    return Json.obj("title", "⭐".repeat(stars) + " " + stars + "/5 · " + who + (code == null ? "" : " · " + code),
      "body", body.toString().trim(), "url", "/admin/ratings?ratingId=" + id, "tag", "rating-" + id);
  }

  static ObjectNode toRating(JsonNode row) {
    String start = Json.str(row, "start_time");
    return Json.obj("id", row.get("id"), "phone", row.get("phone"), "customerName", row.get("customer_name"),
      "bookingId", row.get("booking_id"), "bookingCode", row.get("booking_code"), "bookingDate", row.get("booking_date"),
      "startTime", start == null ? null : start.substring(0, Math.min(5, start.length())), "area", row.get("area"),
      "stars", row.get("stars"), "reasons", row.get("reasons") == null ? Json.arr() : row.get("reasons"),
      "comment", row.get("comment"), "wantsCallback", row.get("wants_callback"), "createdAt", row.get("created_at"));
  }

  /** Ratings for the admin page, newest booking date first; ratings without a booking last. */
  public ArrayNode list() {
    JsonNode rows = unwrap(requireDb().from("ratings").select("*")
      .orderDescNullsLast("booking_date").orderDescNullsLast("start_time").order("created_at", false).limit(1000).execute());
    ArrayNode out = Json.arr();
    for (JsonNode row : Json.list(rows)) out.add(toRating(row));
    return out;
  }
}
