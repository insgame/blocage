package com.example.gardefou

import android.content.Context
import java.security.MessageDigest
import java.util.UUID

data class Category(val id: String, val label: String, val hint: String)

object Categories {
    val all = listOf(
        Category("adult", "Contenus pour adultes", "Filtrés via un DNS familial (Cloudflare 1.1.1.3), liste maintenue à jour"),
        Category("gambling", "Jeux d'argent", "Liste de départ : paris sportifs, poker, casinos en ligne"),
        Category("social", "Réseaux sociaux", "Liste de départ : Facebook, Instagram, TikTok, Snapchat, X, Reddit…")
    )

    // Listes de départ : à compléter selon tes besoins.
    private val lists = mapOf(
        "gambling" to setOf(
            "bet365.com", "winamax.fr", "betclic.fr", "unibet.fr", "unibet.com", "pmu.fr", "zebet.fr",
            "netbet.fr", "pokerstars.fr", "pokerstars.com", "bwin.fr", "partypoker.fr", "1xbet.com",
            "stake.com", "betway.com", "888casino.com", "williamhill.com", "parionssport.fdj.fr"
        ),
        "social" to setOf(
            "facebook.com", "fb.com", "instagram.com", "tiktok.com", "snapchat.com", "x.com",
            "twitter.com", "reddit.com", "pinterest.com", "threads.net", "tumblr.com"
        )
    )

    fun domainsFor(ids: Set<String>): Set<String> = ids.flatMap { lists[it].orEmpty() }.toSet()
}

class Store(ctx: Context) {
    val prefs = ctx.applicationContext.getSharedPreferences("guard", Context.MODE_PRIVATE)

    private fun strings(key: String): Set<String> = prefs.getStringSet(key, emptySet()).orEmpty().toSet()
    private fun save(key: String, v: Set<String>) { prefs.edit().putStringSet(key, v).apply() }

    var blockedApps: Set<String>
        get() = strings("blocked")
        set(v) = save("blocked", v)

    /** package -> minutes par jour */
    var limits: Map<String, Int>
        get() = strings("limits").mapNotNull { s ->
            val i = s.lastIndexOf('=')
            val m = s.substring(i + 1).toIntOrNull()
            if (i > 0 && m != null) s.substring(0, i) to m else null
        }.toMap()
        set(v) = save("limits", v.map { "${it.key}=${it.value}" }.toSet())

    var categories: Set<String>
        get() = strings("categories")
        set(v) = save("categories", v)

    var domains: Set<String>
        get() = strings("domains")
        set(v) = save("domains", v)

    var vpn: Boolean
        get() = prefs.getBoolean("vpn", false)
        set(v) { prefs.edit().putBoolean("vpn", v).apply() }

    var strict: Boolean
        get() = prefs.getBoolean("strict", false)
        set(v) { prefs.edit().putBoolean("strict", v).apply() }

    fun setPin(pin: String) {
        val salt = UUID.randomUUID().toString()
        prefs.edit().putString("salt", salt).putString("pin", hash(pin, salt)).apply()
    }

    fun checkPin(pin: String): Boolean {
        val salt = prefs.getString("salt", null) ?: return false
        return hash(pin, salt) == prefs.getString("pin", null)
    }

    private fun hash(pin: String, salt: String): String =
        MessageDigest.getInstance("SHA-256").digest((salt + pin).toByteArray())
            .joinToString("") { "%02x".format(it) }
}
