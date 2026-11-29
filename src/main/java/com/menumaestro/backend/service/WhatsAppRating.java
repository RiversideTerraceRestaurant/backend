package com.menumaestro.backend.service;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.client.WhatsAppClient.Choice;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.node.ObjectNode;

/**
 * Guest rating on WhatsApp with interactive lists (so only inside the 24-hour window).
 * Step 1: pick 1–5 stars. 5 stars: thank you. 4: small issues, 3: moderate issues, 1–2: serious
 * issues, each as a second list. Serious issues end with "should the manager contact you?".
 * "Something else" asks the guest to type it; that next message is kept as feedback instead of
 * going to RTR AI. Results go to the /wa/test activity log (memory only).
 */
final class WhatsAppRating {
  static final String STAR = "⭐";
  private static final int MAX_PENDING = 300;

  private record Copy(String ask, String button, String section, String thanks5, String reasonButton,
    String askMinor, String askMedium, String askSerious, List<String> starLabels,
    List<Choice> minor, List<Choice> medium, List<Choice> serious,
    String thanksReason, String askOther, String thanksOther, String askManager, String yes, String no, String managerYes, String managerNo) {}

  private static Choice c(String id, String title, String description) { return new Choice(id, title, description); }

  private static final Map<String, Copy> COPY = Map.of(
    "en", new Copy(
      "Thank you for dining at Riverside Terrace! How was your visit? Tap the button and choose a rating.",
      "Rate your visit", "Your rating",
      "Thank you so much! We are glad you enjoyed it and hope to welcome you again soon. 😊",
      "Choose a reason",
      "Thank you! What could have been a little better?",
      "Thank you for your honesty. What did not go well?",
      "We are very sorry your visit was disappointing. What went wrong?",
      List.of("Excellent", "Good", "Okay", "Poor", "Very poor"),
      List.of(c("wait", "Waited a little long", "Food or drinks took a bit longer than expected"),
        c("temp", "Food not hot enough", "A dish arrived a little cool"),
        c("detail", "Small mistake", "e.g. missing cutlery, a small order mix-up"),
        c("table", "Table or seat", "Table position, comfort or tidiness"),
        c("other", "Something else", "Tell us in your own words")),
      List.of(c("wait", "Long wait for food", "Dishes took too long to arrive"),
        c("taste", "Dish not as expected", "Taste or portion was not what you hoped"),
        c("service", "Slow service", "Hard to get the staff's attention"),
        c("noise", "Noise or atmosphere", "Too loud, too hot, or uncomfortable"),
        c("value", "Price vs. quality", "Not worth the price"),
        c("other", "Something else", "Tell us in your own words")),
      List.of(c("food", "Food quality problem", "Spoiled, undercooked or unsafe food"),
        c("staff", "Rude or unhelpful staff", "How you were treated"),
        c("hygiene", "Hygiene or cleanliness", "Dirty table, dishes or restroom"),
        c("bill", "Wrong bill", "Overcharged or wrong items on the bill"),
        c("booking", "Booking not honoured", "Table not ready or booking lost"),
        c("wait", "Very long wait", "Waited far too long to be served"),
        c("other", "Something else", "Tell us in your own words")),
      "Thank you for the feedback. We will pass it on to the team so we can do better next time.",
      "Please tell us what happened in a message. We read every one.",
      "Thank you for telling us. Our team will review it.",
      "Thank you for telling us. Would you like our manager to contact you about this?",
      "Yes, contact me", "No, thanks",
      "Our manager will contact you on this number as soon as possible. We are sorry again.",
      "Understood. Thank you for the feedback, and we are sorry again."),
    "vi", new Copy(
      "Cảm ơn bạn đã dùng bữa tại Riverside Terrace! Bạn thấy bữa ăn thế nào? Bấm nút bên dưới để chấm điểm nhé.",
      "Chấm điểm", "Đánh giá của bạn",
      "Cảm ơn bạn rất nhiều! Rất vui vì bạn hài lòng, hẹn gặp lại bạn lần sau. 😊",
      "Chọn lý do",
      "Cảm ơn bạn! Điều gì có thể tốt hơn một chút?",
      "Cảm ơn bạn đã góp ý thật lòng. Điều gì chưa ổn?",
      "Rất xin lỗi vì trải nghiệm chưa tốt. Đã có chuyện gì xảy ra?",
      List.of("Tuyệt vời", "Tốt", "Tạm được", "Chưa tốt", "Rất tệ"),
      List.of(c("wait", "Chờ hơi lâu", "Món hoặc đồ uống ra chậm hơn mong đợi"),
        c("temp", "Món chưa đủ nóng", "Có món ra hơi nguội"),
        c("detail", "Sơ suất nhỏ", "VD: thiếu dao nĩa, nhầm món nhỏ"),
        c("table", "Bàn hoặc chỗ ngồi", "Vị trí, độ thoải mái hoặc độ gọn gàng"),
        c("other", "Lý do khác", "Kể cho chúng tôi bằng lời của bạn")),
      List.of(c("wait", "Chờ món lâu", "Món ra quá chậm"),
        c("taste", "Món chưa như mong đợi", "Hương vị hoặc khẩu phần chưa ổn"),
        c("service", "Phục vụ chậm", "Khó gọi được nhân viên"),
        c("noise", "Ồn hoặc không gian", "Quá ồn, quá nóng hoặc không thoải mái"),
        c("value", "Giá chưa xứng", "Chất lượng chưa tương xứng giá"),
        c("other", "Lý do khác", "Kể cho chúng tôi bằng lời của bạn")),
      List.of(c("food", "Món ăn có vấn đề", "Hỏng, chưa chín hoặc không an toàn"),
        c("staff", "Nhân viên thiếu lịch sự", "Cách bạn được đối xử"),
        c("hygiene", "Vệ sinh kém", "Bàn, chén đĩa hoặc nhà vệ sinh bẩn"),
        c("bill", "Hoá đơn sai", "Tính dư tiền hoặc sai món"),
        c("booking", "Không giữ bàn đã đặt", "Bàn chưa sẵn sàng hoặc mất đơn đặt"),
        c("wait", "Chờ quá lâu", "Phải chờ rất lâu mới được phục vụ"),
        c("other", "Lý do khác", "Kể cho chúng tôi bằng lời của bạn")),
      "Cảm ơn bạn đã góp ý. Chúng tôi sẽ chuyển tới đội ngũ để làm tốt hơn lần sau.",
      "Bạn nhắn giúp chúng tôi chuyện đã xảy ra nhé. Mọi góp ý đều được đọc kỹ.",
      "Cảm ơn bạn đã chia sẻ. Đội ngũ sẽ xem xét ngay.",
      "Cảm ơn bạn đã cho chúng tôi biết. Bạn có muốn quản lý liên hệ lại với bạn không?",
      "Có, liên hệ tôi", "Không, cảm ơn",
      "Quản lý sẽ liên hệ bạn qua số này sớm nhất có thể. Một lần nữa xin lỗi bạn.",
      "Chúng tôi đã ghi nhận. Cảm ơn góp ý của bạn và một lần nữa xin lỗi bạn."));

  private final WhatsAppClient client;
  private final Consumer<ObjectNode> record;
  /** Guests in the middle of a rating: phone → language and stars (−1 while typing "something else"). */
  private final LinkedHashMap<String, String> language = new LinkedHashMap<>();
  private final LinkedHashMap<String, Integer> awaitingText = new LinkedHashMap<>();

  WhatsAppRating(WhatsAppClient client, Consumer<ObjectNode> record) {
    this.client = client;
    this.record = record;
  }

  static boolean supports(String lang) { return COPY.containsKey(lang); }

  private Copy copy(String phone) {
    synchronized (language) { return COPY.get(language.getOrDefault(phone, "en")); }
  }

  private static <V> void bounded(LinkedHashMap<String, V> map, String key, V value) {
    map.remove(key);
    map.put(key, value);
    if (map.size() > MAX_PENDING) { Iterator<String> oldest = map.keySet().iterator(); oldest.next(); oldest.remove(); }
  }

  private void log(String phone, String text, WhatsAppClient.Result result) {
    record.accept(Json.obj("direction", "out", "phone", phone, "text", text, "mode", "rating", "sent", result.ok(),
      "messageId", result.messageId(), "error", result.error()));
  }

  private void rating(String phone, int stars, String reason, String text) {
    record.accept(Json.obj("direction", "rating", "phone", phone, "stars", stars, "reason", reason, "text", text));
  }

  /** Step 1: the rating list. */
  WhatsAppClient.Result ask(String phone, String lang) {
    String chosen = supports(lang) ? lang : "en";
    synchronized (language) { bounded(language, phone, chosen); }
    Copy copy = COPY.get(chosen);
    List<Choice> rows = new java.util.ArrayList<>();
    for (int stars = 5; stars >= 1; stars--) rows.add(c("rate:" + stars, STAR.repeat(stars), copy.starLabels().get(5 - stars)));
    WhatsAppClient.Result result = client.sendList(phone, copy.ask(), copy.button(), copy.section(), rows);
    log(phone, copy.ask() + " [1–5 ⭐ list]", result);
    return result;
  }

  private static List<Choice> reasons(Copy copy, int stars) {
    return stars >= 4 ? copy.minor() : stars == 3 ? copy.medium() : copy.serious();
  }

  /** Handles a tap on one of our list rows or buttons; returns false when the id is not ours. */
  boolean onChoice(String phone, String id, String title) {
    if (id == null) return false;
    Copy copy = copy(phone);
    if (id.startsWith("rate:")) {
      int stars = Integer.parseInt(id.substring(5));
      if (stars == 5) {
        rating(phone, 5, null, null);
        log(phone, copy.thanks5(), client.sendText(phone, copy.thanks5()));
        return true;
      }
      rating(phone, stars, null, "waiting for a reason");
      String question = stars == 4 ? copy.askMinor() : stars == 3 ? copy.askMedium() : copy.askSerious();
      List<Choice> rows = reasons(copy, stars).stream().map(row -> c("why:" + stars + ":" + row.id(), row.title(), row.description())).toList();
      log(phone, question + " [reasons for " + stars + "⭐]", client.sendList(phone, question, copy.reasonButton(), STAR.repeat(stars), rows));
      return true;
    }
    if (id.startsWith("why:")) {
      String[] parts = id.split(":", 3);
      int stars = Integer.parseInt(parts[1]);
      String reason = parts[2];
      if ("other".equals(reason)) {
        synchronized (awaitingText) { bounded(awaitingText, phone, stars); }
        log(phone, copy.askOther(), client.sendText(phone, copy.askOther()));
        return true;
      }
      rating(phone, stars, reason, title);
      if (stars <= 2) {
        log(phone, copy.askManager(), client.sendButtons(phone, copy.askManager(),
          List.of(c("mgr:yes:" + stars, copy.yes(), null), c("mgr:no:" + stars, copy.no(), null))));
      } else {
        log(phone, copy.thanksReason(), client.sendText(phone, copy.thanksReason()));
      }
      return true;
    }
    if (id.startsWith("mgr:")) {
      boolean yes = id.startsWith("mgr:yes");
      int stars = Integer.parseInt(id.substring(id.lastIndexOf(':') + 1));
      rating(phone, stars, yes ? "manager_contact_requested" : "no_contact", yes ? "Guest wants the manager to call back" : null);
      String reply = yes ? copy.managerYes() : copy.managerNo();
      log(phone, reply, client.sendText(phone, reply));
      return true;
    }
    return false;
  }

  /** "Something else": the guest's next text is feedback, not a question for RTR AI. */
  boolean onText(String phone, String text) {
    Integer stars;
    synchronized (awaitingText) { stars = awaitingText.remove(phone); }
    if (stars == null) return false;
    rating(phone, stars, "other", text);
    Copy copy = copy(phone);
    if (stars <= 2) {
      log(phone, copy.askManager(), client.sendButtons(phone, copy.askManager(),
        List.of(c("mgr:yes:" + stars, copy.yes(), null), c("mgr:no:" + stars, copy.no(), null))));
    } else {
      log(phone, copy.thanksOther(), client.sendText(phone, copy.thanksOther()));
    }
    return true;
  }
}
