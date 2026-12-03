package com.caner.ekosistem.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Eşleşmiş cihazlar (dizideki sıra korunur; `peers.json`). */
class PeerStore private constructor(private val file: File, initial: List<Peer>) {
    private val lock = Any()
    private val items = ArrayList(initial)

    fun all(): List<Peer> = synchronized(lock) { items.toList() }

    fun get(id: String): Peer? = synchronized(lock) { items.firstOrNull { it.id == id } }

    fun bySecret(secret: String): Peer? = synchronized(lock) { items.firstOrNull { it.secret == secret } }

    fun add(peer: Peer) = synchronized(lock) {
        items.removeAll { it.id == peer.id || it.secret == peer.secret }
        items.add(peer)
        persistLocked()
    }

    fun remove(id: String) = synchronized(lock) {
        items.removeAll { it.id == id }
        persistLocked()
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
                        Peer.fromJson(o)?.let { items.add(it) }
                    }
                }
            } catch (e: Exception) {
                // Bozuk dosya: boş listeyle devam et.
            }
            return PeerStore(file, items)
        }

        fun inMemory(vararg peers: Peer): PeerStore = PeerStore(File(System.getProperty("java.io.tmpdir"), "peers-unused.json"), peers.toList())
    }
}
