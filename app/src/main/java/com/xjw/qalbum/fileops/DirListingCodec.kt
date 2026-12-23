package com.xjw.qalbum.fileops

import java.io.DataInputStream
import java.io.DataOutputStream

/** [IFileOps.listDirs] 写进管道的格式：每个目录先是错误码与项数，再是各项的名字、大小与修改时间 */
internal object DirListingCodec {
    class Entry(val name: String, val size: Long, val mtimeMs: Long)

    /** [errno] 不为 0 时这个目录读不了；目录不存在算空目录 */
    class Listing(val errno: Int, val entries: List<Entry> = emptyList())

    fun write(out: DataOutputStream, listing: Listing) {
        out.writeInt(listing.errno)
        out.writeInt(listing.entries.size)
        for (entry in listing.entries) {
            out.writeUTF(entry.name)
            out.writeLong(entry.size)
            out.writeLong(entry.mtimeMs)
        }
    }

    fun read(input: DataInputStream): Listing {
        val errno = input.readInt()
        return Listing(errno, List(input.readInt()) { Entry(input.readUTF(), input.readLong(), input.readLong()) })
    }
}
