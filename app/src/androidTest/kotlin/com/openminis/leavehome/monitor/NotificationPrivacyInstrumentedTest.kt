// SPDX-License-Identifier: Apache-2.0

package com.openminis.leavehome.monitor

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.leavehome.IsolatedPrefsContext
import com.openminis.leavehome.RealPrefsGuard
import com.openminis.leavehome.data.MonitoringAccess
import com.openminis.leavehome.data.TaskOccurrenceKey
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** 只构建 Notification，从不 notify/send；屏蔽 NotificationManager，连真实渠道也不创建。 */
@RunWith(AndroidJUnit4::class)
class NotificationPrivacyInstrumentedTest {
  private lateinit var isolated: IsolatedPrefsContext
  private lateinit var context: Context
  private var realPrefsBefore = ""
  private val secretTitle = "Fixture PRIVATE task title never on notification"
  private val fixtureKey = TaskOccurrenceKey("fixture-task", "fixture-window", LocalDate.of(2030, 1, 7))

  @Before fun setUp() {
    val base = InstrumentationRegistry.getInstrumentation().targetContext
    realPrefsBefore = RealPrefsGuard.fingerprint(base)
    isolated = IsolatedPrefsContext(base)
    isolated.cleanup()
    context = object : ContextWrapper(isolated) {
      override fun getApplicationContext(): Context = this
      override fun getSystemService(name: String): Any? =
        if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
    }
  }

  @After fun tearDown() {
    isolated.cleanup()
    assertEquals(realPrefsBefore, RealPrefsGuard.fingerprint(InstrumentationRegistry.getInstrumentation().targetContext))
  }

  private fun reminder(silent: Boolean = false, titles: List<String> = listOf(secretTitle)): Notification =
    requireNotNull(NotificationHelper.buildReminderNotification(
      context, titles, "fixture-notification-round", 123456789L, silent,
      completions = listOf(NotificationHelper.CompletionAction.of(fixtureKey, secretTitle)),
    ))

  private fun assertNoFixtureText(notification: Notification) {
    listOf(
      Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT,
      Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_SUMMARY_TEXT,
    ).forEach { field ->
      assertFalse("不得泄露标题: $field", notification.extras.getCharSequence(field)?.contains(secretTitle) == true)
    }
    assertTrue(notification.actions.isNullOrEmpty())
    assertNull(notification.tickerText)
  }

  private fun assertOpenAppOnly(pending: PendingIntent?) {
    assertNotNull(pending)
    assertEquals(context.packageName, pending!!.creatorPackage)
    assertEquals(NotificationHelper.openAppIntent(context), pending)
    if (Build.VERSION.SDK_INT >= 31) assertTrue(pending.isActivity)
  }

  @Test fun reminderAndPublicVersionNeverExposeTaskTitleOrCompletionActions() {
    val notification = reminder(titles = listOf(secretTitle, secretTitle))
    assertNoFixtureText(notification)
    assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
    assertEquals(NotificationHelper.PUBLIC_TITLE, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    assertEquals("${NotificationHelper.PUBLIC_TEXT} · 2 项待办", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    assertOpenAppOnly(notification.contentIntent)
    assertEquals(0, notification.flags and Notification.FLAG_AUTO_CANCEL)
    val pending = requireNotNull(notification.deleteIntent)
    if (Build.VERSION.SDK_INT >= 31) assertTrue(pending.isBroadcast)
    val publicVersion = requireNotNull(notification.publicVersion)
    assertNoFixtureText(publicVersion)
    assertEquals(Notification.VISIBILITY_PUBLIC, publicVersion.visibility)
    assertEquals(NotificationHelper.PUBLIC_TEXT, publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    assertOpenAppOnly(publicVersion.contentIntent)
    assertNull(publicVersion.deleteIntent)
  }

  @Test fun singleTaskStillUsesGenericCountRatherThanItsTitle() {
    val notification = reminder()
    assertNoFixtureText(notification)
    assertEquals("${NotificationHelper.PUBLIC_TEXT} · 1 项待办", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
  }

  @Test fun silentRefreshSuppressesSoundAndVibrationIncludingChannelBuilds() {
    val notification = reminder(silent = true)
    assertNull(notification.sound)
    assertNull(notification.vibrate)
    assertEquals(0, notification.defaults and (Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE))
    assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    if (Build.VERSION.SDK_INT >= 26) {
      assertEquals(MonitoringAccess.CHANNEL_REMINDER, notification.channelId)
      assertEquals(Notification.GROUP_ALERT_SUMMARY, notification.groupAlertBehavior)
    }
  }

  @Test fun audibleReminderAllowsRepeatAlertAndLegacySoundPlusVibration() {
    val notification = reminder(silent = false)
    assertEquals(0, notification.flags and Notification.FLAG_ONLY_ALERT_ONCE)
    if (Build.VERSION.SDK_INT < 26) {
      val defaults = Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE
      assertEquals(defaults, notification.defaults and defaults)
    } else {
      assertEquals(MonitoringAccess.CHANNEL_REMINDER, notification.channelId)
      // O+ 声音/振动由实际渠道与用户设置决定；这里只断言没有静默 group 策略。
      assertEquals(Notification.GROUP_ALERT_ALL, notification.groupAlertBehavior)
    }
  }

  @Test fun serviceNotificationAlsoOnlyOpensAppAndRemainsSecretAndSilent() {
    val notification = NotificationHelper.buildServiceNotification(context, "Fixture generic monitor status")
    assertNoFixtureText(notification)
    assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
    assertOpenAppOnly(notification.contentIntent)
    assertEquals(0, notification.flags and Notification.FLAG_AUTO_CANCEL)
    assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    assertNull(notification.sound)
    assertNull(notification.vibrate)
    assertNull(notification.deleteIntent)
  }

  @Test fun emptyReminderDoesNotBuildAnything() {
    assertNull(NotificationHelper.buildReminderNotification(context, emptyList(), "fixture-empty", 123L))
  }
}
