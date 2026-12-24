package dev.apksim;

import android.app.PendingIntent;
import android.media.MediaRecorder;
import android.telephony.SmsManager;
import java.util.ArrayList;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import dev.apksim.video.ShadowSimMediaRecorder;
import org.robolectric.shadows.ShadowSmsManager;

/**
 * Robolectric's stand-ins for subsystems apksim lacks, unchanged but for one line the first time an app really uses one
 * ({@link KnownGaps#used}): they do nothing and say nothing, so a message is never sent and a recording is empty, with
 * no cause to find. Creating the object is no use. (WebView's is ShadowSimWebView, which says the same where the
 * runtime has no browser.) Lazy (SimRunner.BASE_SHADOWS): an app that only refers to these classes loads none of it.
 */
final class ShadowKnownGaps {
  private ShadowKnownGaps() {}

  @Implements(SmsManager.class)
  public static class ShadowAnnouncedSmsManager extends ShadowSmsManager {
    @org.robolectric.annotation.RealObject private android.telephony.SmsManager realSmsManager;

    @Implementation
    protected int getSubscriptionId() {
      int subId = org.robolectric.util.ReflectionHelpers.getField(realSmsManager, "mSubId");
      return subId == android.telephony.SubscriptionManager.DEFAULT_SUBSCRIPTION_ID
          ? android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID
          : subId;
    }

    @Implementation
    @Override
    protected void sendTextMessage(String to, String center, String text, PendingIntent sent, PendingIntent delivered) {
      KnownGaps.used("telephony-sms", "SmsManager.sendTextMessage");
      super.sendTextMessage(to, center, text, sent, delivered);
    }

    @Implementation
    @Override
    protected void sendTextMessage(String to, String center, String text, PendingIntent sent, PendingIntent delivered, long id) {
      KnownGaps.used("telephony-sms", "SmsManager.sendTextMessage");
      super.sendTextMessage(to, center, text, sent, delivered, id);
    }

    @Implementation
    @Override
    protected void sendMultipartTextMessage(String to, String center, ArrayList<String> parts, ArrayList<PendingIntent> sent,
        ArrayList<PendingIntent> delivered) {
      KnownGaps.used("telephony-sms", "SmsManager.sendMultipartTextMessage");
      super.sendMultipartTextMessage(to, center, parts, sent, delivered);
    }
  }

  @Implements(MediaRecorder.class)
  public static class ShadowAnnouncedMediaRecorder extends ShadowSimMediaRecorder {
    @Implementation
    @Override
    protected void start() {
      if (hasAudio()) KnownGaps.used("microphone", "MediaRecorder.start");
      super.start();
    }
  }
}
