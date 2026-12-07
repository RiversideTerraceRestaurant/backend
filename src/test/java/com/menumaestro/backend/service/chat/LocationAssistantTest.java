package com.menumaestro.backend.service.chat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LocationAssistantTest {
  @Test
  void recognisesAddressQuestions() {
    for (String text : new String[] {"Địa chỉ nhà hàng ở đâu?", "quán nằm ở đâu vậy", "chỉ đường giúp mình", "What's your address?", "Where are you located?",
        "how do I get there", "Send me the Google Maps link", "주소가 어디예요?", "住所を教えてください", "餐厅在哪里？", "Какой у вас адрес?", "¿Dónde está el restaurante?",
        "Où se trouve le restaurant ?", "Dove si trova il ristorante?", "ร้านอยู่ที่ไหน", "Alamat restoran di mana?"}) {
      assertTrue(LocationAssistant.isAddressQuestion(text), text);
    }
  }

  @Test
  void ignoresOtherQuestions() {
    for (String text : new String[] {"Có pizza chay không?", "Recommend a pasta", "Mấy giờ mở cửa?", "Is the carbonara spicy?", "Đặt bàn 4 người tối nay", ""}) {
      assertFalse(LocationAssistant.isAddressQuestion(text), text);
    }
  }
}
