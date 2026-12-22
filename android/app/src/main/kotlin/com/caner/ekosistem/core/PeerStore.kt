package com.caner.ekosistem.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Eşleşmiş cihazlar (dizideki sıra korunur; `peers.json`). */
class PeerStore private constructor(private val file: File, initial: List<Peer>) {
    private val lock = Any()
    private val items = ArrayList(initial)

    fun all(): List<Peer> = synchronized(lock) { items.toList() }

    fun get(id: String): Peer? = synchronized(lock) { items.firstOrNull { it.id == id } }

    /** Sır karşılaştırması sabit zamanlıdır; Bearer sırrının bayt bayt sızdırılması engellenir. */
    fun bySecret(secret: String): Peer? = synchronized(lock) {
        val given = secret.toByteArray()
        items.firstOrNull { MessageDigest.isEqual(it.secret.toByteArray(), given) }
    }

    /** Kaydeder; yeniden eşleşen cihazda kullanıcının verdiği ad korunur. Saklanan kaydı döndürür. */
    fun add(peer: Peer): Peer = synchronized(lock) {
        val stored = if (peer.alias == null) peer.copy(alias = items.firstOrNull { it.id == peer.id }?.alias) else peer
        items.removeAll { it.id == peer.id || it.secret == peer.secret }
        items.add(stored)
        persistLocked()
        stored
    }

    /** Kaydı siler ve silineni döndürür; yoksa null. */
    fun remove(id: String): Peer? = synchronized(lock) {
        val removed = items.firstOrNull { it.id == id } ?: return null
        items.remove(removed)
        persistLocked()
        removed
    }

    /** Cihaza kullanıcı adı verir; boş ad takma adı kaldırır. */
    fun rename(id: String, alias: String?): Peer? = synchronized(lock) {
        val cleaned = alias?.trim()?.takeIf { it.isNotEmpty() }
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return null
        items[index] = items[index].copy(alias = cleaned)
        persistLocked()
        items[index]
    }

    private fun persistLocked() {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        val text = JSONObject().put("version", 1).put("peers", arr).toString(2)
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            // Kaydedilemezse eşleşmeler yalnızca bu oturumda kalır.
        }
    }

    companion object {
        fun load(dir: File): PeerStore {
            val file = File(dir, "peers.json")
            val items = ArrayList<Peer>()
            try {
                if (file.exists()) {
                    val arr = JSONObject(file.readText()).optJSONArray("peers") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val peer = Peer.fromJson(o) ?: continue
                        // Parmak izi geçersiz kayıt (eski, sabitlemesiz eşleşme) bağlanamaz; yeniden eşleşme gerekir.
                        if (!Protocol.isFingerprint(peer.fingerprint)) continue
                        items.add(peer)
                    }
                }
            } catch (e: Exception) {
                // Bozuk dosya: üzerine yazılmaz, kenara alınır ve boş listeyle devam edilir.
                runCatching { file.renameTo(File(dir, "peers.corrupt-${System.currentTimeMillis()}.json")) }
            }
            return PeerStore(file, items)
        }

        fun inMemory(vararg peers: Peer): PeerStore = PeerStore(File(System.getProperty("java.io.tmpdir"), "peers-unused.json"), peers.toList())
    }
}
