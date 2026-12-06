package com.awd.teledrive.vault

/** Folder tree rules of the Vault. Pure functions, covered by unit tests. */
object VaultTree {
    const val ROOT = "0"

    private fun byId(entries: List<VaultEntry>): Map<String, VaultEntry> = entries.associateBy { it.id }

    /** An entry shows in the normal view when neither it nor any parent folder is in the trash. */
    fun isLive(entry: VaultEntry, entries: List<VaultEntry>): Boolean {
        val map = byId(entries)
        var current: VaultEntry? = entry
        var guard = 0
        while (current != null && guard++ < 200) {
            if (current.isTrashed) return false
            val parent = current.parentId
            if (parent == ROOT) return true
            current = map[parent] ?: return true // a missing parent is treated as the top level
        }
        return false
    }

    /** Live entries directly inside [folderId]. */
    fun children(entries: List<VaultEntry>, folderId: String): List<VaultEntry> {
        val map = byId(entries)
        return entries.filter { e ->
            val parent = if (e.parentId != ROOT && !map.containsKey(e.parentId)) ROOT else e.parentId
            parent == folderId && isLive(e, entries)
        }
    }

    /** A folder stays addressable until every direct child has a confirmed deletion. */
    fun deletableFolders(folders: List<VaultEntry.Folder>, entries: List<VaultEntry>, removed: Set<String>): List<VaultEntry.Folder> {
        val occupied = entries.filter { it.id !in removed }.mapTo(HashSet()) { it.parentId }
        return folders.filter { it.id !in removed && it.id !in occupied }
    }

    /** Every folder or file below [folderId] (not including it). */
    fun descendants(entries: List<VaultEntry>, folderId: String): List<VaultEntry> {
        val result = ArrayList<VaultEntry>()
        val queue = ArrayDeque<String>()
        val seen = HashSet<String>()
        queue.add(folderId)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!seen.add(current)) continue
            for (e in entries) {
                if (e.parentId == current) {
                    result.add(e)
                    if (e is VaultEntry.Folder) queue.add(e.id)
                }
            }
        }
        return result
    }

    /** Things the user put in the trash: trashed entries whose parent folder is not itself trashed. */
    fun trashRoots(entries: List<VaultEntry>): List<VaultEntry> {
        val map = byId(entries)
        return entries.filter { e ->
            e.isTrashed && (e.parentId == ROOT || map[e.parentId]?.isTrashed != true)
        }.sortedByDescending { it.trashedAt }
    }

    /** Folders from the top to [folderId], for the path line. Empty for the top level. */
    fun path(entries: List<VaultEntry>, folderId: String): List<VaultEntry.Folder> {
        val map = byId(entries)
        val out = ArrayList<VaultEntry.Folder>()
        var current = folderId
        var guard = 0
        while (current != ROOT && guard++ < 200) {
            val f = map[current] as? VaultEntry.Folder ?: break
            out.add(0, f)
            current = f.parentId
        }
        return out
    }

    /** True when moving [folder] into [target] would put it inside itself. */
    fun wouldLoop(entries: List<VaultEntry>, folder: VaultEntry.Folder, target: String): Boolean {
        if (target == folder.id) return true
        return descendants(entries, folder.id).any { it.id == target }
    }

    /** Entries older than [days] in the trash (top level only), to be deleted for good. */
    fun expiredTrash(entries: List<VaultEntry>, nowSec: Long, days: Int): List<VaultEntry> =
        trashRoots(entries).filter { nowSec - it.trashedAt >= days * 86_400L }
}
