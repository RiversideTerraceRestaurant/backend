package com.menumaestro.backend.scheduler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RatingRequestJobTest {
  @Test
  void onlyRealPhoneNumbersAreAsked() {
    assertTrue(RatingRequestJob.hasPhone("+84773304009"));
    assertTrue(RatingRequestJob.hasPhone("0773 304 009"));
    assertFalse(RatingRequestJob.hasPhone("0000000000"));
    assertFalse(RatingRequestJob.hasPhone(null));
    assertFalse(RatingRequestJob.hasPhone("123"));
  }
}
