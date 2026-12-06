package r3.source

import r3.io.Writable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

class ListWritable<T : Writable>(val list: List<T>) : Writable {
	override fun write(dos: DataOutputStream) {
		dos.writeInt(list.size)
		for (x in list) {
			x.write(dos)
		}
	}

	companion object {
		fun <T : Writable> read(
			dis: DataInputStream,
			read: (DataInputStream) -> T,
			maxItems: Int = 100_000
		): ListWritable<T> {
			val len = dis.readInt()
			if (len < 0 || len > maxItems) {
				throw IOException("Invalid ListWritable size: $len")
			}
			val list = ArrayList<T>(minOf(len, 1024))
			repeat(len) {
				list.add(read(dis))
			}
			return ListWritable(list)
		}
	}
}
