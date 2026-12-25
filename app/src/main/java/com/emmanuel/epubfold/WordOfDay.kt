package com.emmanuel.epubfold

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.util.Calendar

/**
 * «Palabra del día»: un aviso diario con una palabra de tu vocabulario que toca repasar
 * (o, si estás al día, la que hace más tiempo que no ves), con su significado.
 */
object WordOfDay {

    const val ACTION = "epubfold.WORD_OF_DAY"

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("vocab", Context.MODE_PRIVATE)

    fun isOn(c: Context) = sp(c).getBoolean("wordOfDay", false)
    fun minute(c: Context) = sp(c).getInt("wordOfDayMin", 10 * 60)

    fun set(c: Context, on: Boolean, minute: Int = minute(c)) {
        sp(c).edit().putBoolean("wordOfDay", on).putInt("wordOfDayMin", minute).apply()
        schedule(c)
    }

    private fun pending(c: Context) = PendingIntent.getBroadcast(
        c, 1, Intent(c, ReminderReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun schedule(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        am.cancel(pending(c))
        if (!isOn(c)) return
        val m = minute(c)
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, m / 60)
            set(Calendar.MINUTE, m % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP, cal.timeInMillis, AlarmManager.INTERVAL_DAY, pending(c))
    }

    /** La palabra que toca hoy: la más atrasada en el repaso, o la que menos se ha visto. */
    fun pick(c: Context): VocabWord? {
        val v = Vocabulary(c)
        val withMeaning = v.words.filter { it.summary.isNotBlank() }
        if (withMeaning.isEmpty()) return null
        val now = System.currentTimeMillis()
        return withMeaning.filter { it.due <= now }.minByOrNull { it.due }
            ?: withMeaning.minByOrNull { it.box * 1_000_000_000_000L + it.updated }
    }

    fun show(c: Context) {
        val w = pick(c) ?: return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("word", "Palabra del día", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            c, 301, Intent(c, VocabActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val body = buildString {
            append(w.summary)
            if (w.context.isNotBlank()) append("\n\n“").append(w.context.take(220)).append("”")
            if (w.book.isNotBlank()) append("\n— ").append(w.book)
        }
        runCatching {
            nm.notify(44, NotificationCompat.Builder(c, "word")
                .setSmallIcon(R.drawable.ic_book)
                .setContentTitle("Palabra del día: ${w.word}")
                .setContentText(w.summary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        }
    }
}
