package com.menumaestro.backend.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.client.supabase.PostgrestResult;
import com.menumaestro.backend.client.supabase.SupabaseClient;
import com.menumaestro.backend.config.AppConfig;
import com.menumaestro.backend.config.BeansConfig.ServiceDatabase;
import com.menumaestro.backend.exception.ApiException;
import com.menumaestro.backend.service.ReservationRules;
import com.menumaestro.backend.service.WhatsAppService;
import com.menumaestro.backend.util.Json;

import jakarta.annotation.PreDestroy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Every night at 22:00 (restaurant time) sends the WhatsApp rating form to the guests of the day's
 * confirmed bookings that have a phone number. Each booking is asked once (bookings.rating_requested_at),
 * and a guest with several bookings that day gets one message.
 */
@Component
public class RatingRequestJob {
  private static final Logger log = LoggerFactory.getLogger(RatingRequestJob.class);
  static final int HOUR = 22;
  private static final List<String> SEATED = List.of("APPROVED", "COMPLETED");

  public record Result(String date, int bookings, int sent, List<String> failed) {}

  private final SupabaseClient db;
  private final WhatsAppService whatsapp;
  private final ZoneId zone;
  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("rating-requests").factory());

  public RatingRequestJob(ServiceDatabase database, WhatsAppService whatsapp, AppConfig config) {
    this.db = database.client();
    this.whatsapp = whatsapp;
    this.zone = ZoneId.of(config.timeZone());
  }

  @EventListener(ApplicationReadyEvent.class)
  void start() {
    if (db == null || !whatsapp.account().canSend()) return;
    ZonedDateTime now = ZonedDateTime.now(zone);
    long delay = Duration.between(now, BookingBackupJob.nextRun(now, HOUR)).toMinutes();
    scheduler.scheduleAtFixedRate(() -> {
      try {
        Result result = run(null);
        log.info(Json.stringify(Json.obj("event", "rating.requests_sent", "date", result.date(), "bookings", result.bookings(), "sent", result.sent(), "failed", result.failed().size())));
      } catch (Exception error) {
        log.warn(Json.stringify(Json.obj("event", "rating.requests_failed", "error", String.valueOf(error.getMessage()))));
      }
    }, delay, TimeUnit.DAYS.toMinutes(1), TimeUnit.MINUTES);
  }

  @PreDestroy
  void stop() { scheduler.shutdownNow(); }

  private static JsonNode unwrap(PostgrestResult result) {
    if (result.failed()) throw new ApiException(502, "Database request failed: " + result.error().message());
    return result.data();
  }

  /** Whether the stored phone is a real number (not the admin placeholder). */
  static boolean hasPhone(String phone) {
    String digits = phone == null ? "" : phone.replaceAll("\\D", "");
    return digits.length() >= 8 && !digits.equals(ReservationRules.PLACEHOLDER_PHONE);
  }

  /** Sends the rating requests for `date` (default today); safe to run again, asked bookings are skipped. */
  public synchronized Result run(String date) {
    if (db == null) throw new ApiException(503, "Database is not configured.");
    String day = date != null ? date : ZonedDateTime.now(zone).toLocalDate().toString();
    JsonNode rows = unwrap(db.from("bookings").select("id, customer_phone, status").eq("booking_date", day)
      .in("status", SEATED).isNull("rating_requested_at").order("start_time").execute());
    List<JsonNode> bookings = Json.list(rows).stream().filter(row -> hasPhone(Json.str(row, "customer_phone"))).toList();
    Set<String> asked = new LinkedHashSet<>();
    List<String> failed = new ArrayList<>();
    int sent = 0;
    for (JsonNode booking : bookings) {
      String phone = WhatsAppClient.internationalPhone(Json.str(booking, "customer_phone"));
      boolean ok = asked.contains(phone);
      if (!ok) {
        WhatsAppClient.Result result = whatsapp.requestRating(phone);
        ok = result.ok();
        if (ok) { asked.add(phone); sent++; }
        else failed.add("+" + phone + ": " + result.error());
      }
      if (ok) {
        ObjectNode mark = Json.obj("rating_requested_at", Instant.now().toString());
        unwrap(db.from("bookings").update(mark).eq("id", booking.get("id").asLong()).execute());
      }
    }
    return new Result(day, bookings.size(), sent, failed);
  }
}
