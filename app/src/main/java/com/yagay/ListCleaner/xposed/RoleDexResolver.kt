package com.yagay.ListCleaner.xposed

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Minimal, zero-dependency DEX reader used solely to disambiguate R8-renamed
 * `Role.getQualifyingPackagesAsUser(UserHandle, Context)` inside `PermissionController`.
 *
 * It only inspects the single target `class_def` and checks which candidate method
 * invokes `RoleBehavior.getQualifyingPackagesAsUser`, keeping startup overhead negligible.
 */
internal object RoleDexResolver {
    private const val DEX_MAGIC_PREFIX = "dex\n"
    private const val METHOD_PROTO_QUALIFYING_LIST =
        "(Landroid/os/UserHandle;Landroid/content/Context;)Ljava/util/List;"
    private const val TARGET_BEHAVIOR_METHOD_NAME = "getQualifyingPackagesAsUser"

    private val ROLE_TO_STRING_NAME_REGEX = Regex("""Role\{mName='([^']+)'""")

    internal fun extractRoleNameFromToString(text: String?): String? {
        if (text.isNullOrEmpty()) return null
        return ROLE_TO_STRING_NAME_REGEX.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
    }

    /**
     * Searches [apkPaths] for a DEX containing [roleClassName] and returns the name of the
     * virtual method in [candidateMethodNames] with signature `(UserHandle, Context) -> List`
     * whose bytecode invokes [behaviorMethodName] on [behaviorInterfaceName] (when provided)
     * or any type whose first parameter is [roleClassName].
     */
    internal fun findQualifyingPackagesMethodName(
        apkPaths: Collection<String>,
        roleClassName: String,
        candidateMethodNames: Set<String>,
        behaviorInterfaceName: String? = null,
        behaviorMethodName: String = TARGET_BEHAVIOR_METHOD_NAME,
    ): String? {
        if (candidateMethodNames.isEmpty()) return null
        val roleDescriptor = toDescriptor(roleClassName)
        val behaviorDescriptor = behaviorInterfaceName?.let(::toDescriptor)
        val behaviorProto = "(${roleDescriptor}Landroid/os/UserHandle;Landroid/content/Context;)Ljava/util/List;"

        for (path in apkPaths) {
            if (path.isBlank()) continue
            val file = File(path)
            if (!file.isFile || !file.canRead()) continue
            val found = runCatching {
                ZipFile(file).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.name.endsWith(".dex") || entry.name.contains('/')) continue
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        val match = findInDexBytes(
                            dexBytes = bytes,
                            roleDescriptor = roleDescriptor,
                            candidateMethodNames = candidateMethodNames,
                            behaviorDescriptor = behaviorDescriptor,
                            behaviorProto = behaviorProto,
                            behaviorMethodName = behaviorMethodName,
                        )
                        if (match != null) return@use match
                    }
                    null
                }
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    internal fun findInDexBytes(
        dexBytes: ByteArray,
        roleDescriptor: String,
        candidateMethodNames: Set<String>,
        behaviorDescriptor: String?,
        behaviorProto: String,
        behaviorMethodName: String = TARGET_BEHAVIOR_METHOD_NAME,
    ): String? {
        if (dexBytes.size < 0x70) return null
        val magic = String(dexBytes, 0, 4, Charsets.ISO_8859_1)
        if (magic != DEX_MAGIC_PREFIX) return null

        val buf = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringIdsSize = buf.getInt(0x38)
        val stringIdsOff = buf.getInt(0x3C)
        val typeIdsSize = buf.getInt(0x40)
        val typeIdsOff = buf.getInt(0x44)
        val protoIdsSize = buf.getInt(0x48)
        val protoIdsOff = buf.getInt(0x4C)
        val methodIdsSize = buf.getInt(0x58)
        val methodIdsOff = buf.getInt(0x5C)
        val classDefsSize = buf.getInt(0x60)
        val classDefsOff = buf.getInt(0x64)

        val reader = DexTableReader(
            dexBytes = dexBytes,
            buf = buf,
            stringIdsSize = stringIdsSize,
            stringIdsOff = stringIdsOff,
            typeIdsSize = typeIdsSize,
            typeIdsOff = typeIdsOff,
            protoIdsSize = protoIdsSize,
            protoIdsOff = protoIdsOff,
            methodIdsSize = methodIdsSize,
            methodIdsOff = methodIdsOff,
        )

        val targetMethodIds = HashSet<Int>()
        for (methodIdx in 0 until methodIdsSize) {
            val mOff = methodIdsOff + methodIdx * 8
            val nameIdx = buf.getInt(mOff + 4)
            if (reader.readString(nameIdx) != behaviorMethodName) continue
            val classIdx = buf.getShort(mOff).toInt() and 0xFFFF
            val protoIdx = buf.getShort(mOff + 2).toInt() and 0xFFFF
            val classDesc = reader.readTypeDescriptor(classIdx)
            val matchesClass = behaviorDescriptor == null || classDesc == behaviorDescriptor
            if (matchesClass && reader.readProtoSignature(protoIdx) == behaviorProto) {
                targetMethodIds.add(methodIdx)
            }
        }
        if (targetMethodIds.isEmpty()) return null

        for (classIdx in 0 until classDefsSize) {
            val cOff = classDefsOff + classIdx * 32
            val typeIdx = buf.getInt(cOff)
            if (reader.readTypeDescriptor(typeIdx) != roleDescriptor) continue
            val classDataOff = buf.getInt(cOff + 24)
            if (classDataOff == 0) return null

            val cursor = UlebCursor(dexBytes, classDataOff)
            val staticFieldsSize = cursor.readUleb128()
            val instanceFieldsSize = cursor.readUleb128()
            val directMethodsSize = cursor.readUleb128()
            val virtualMethodsSize = cursor.readUleb128()

            skipEncodedFields(cursor, staticFieldsSize + instanceFieldsSize)
            skipEncodedMethods(cursor, directMethodsSize)

            var methodIdx = 0
            for (i in 0 until virtualMethodsSize) {
                methodIdx += cursor.readUleb128()
                cursor.readUleb128() // access_flags
                val codeOff = cursor.readUleb128()
                if (codeOff == 0) continue

                val mOff = methodIdsOff + methodIdx * 8
                if (methodIdx !in 0 until methodIdsSize) continue
                val name = reader.readString(buf.getInt(mOff + 4))
                if (name !in candidateMethodNames) continue
                val protoIdx = buf.getShort(mOff + 2).toInt() and 0xFFFF
                if (reader.readProtoSignature(protoIdx) != METHOD_PROTO_QUALIFYING_LIST) continue

                if (codeItemInvokesAny(buf, codeOff, targetMethodIds)) {
                    return name
                }
            }
            return null
        }
        return null
    }

    private fun codeItemInvokesAny(
        buf: ByteBuffer,
        codeOff: Int,
        targetMethodIds: Set<Int>,
    ): Boolean {
        val insnsSize = buf.getInt(codeOff + 12)
        if (insnsSize <= 0) return false
        val insnsStart = codeOff + 16
        val limit = buf.limit()
        if (insnsStart + insnsSize * 2 > limit) return false

        var pc = 0
        while (pc < insnsSize) {
            val unitOffset = insnsStart + pc * 2
            val firstUnit = buf.getShort(unitOffset).toInt() and 0xFFFF
            val opcode = firstUnit and 0xFF
            if (opcode == 0x00) {
                when (firstUnit) {
                    0x0100 -> { // packed-switch-payload
                        if (pc + 1 >= insnsSize) return false
                        val size = buf.getShort(unitOffset + 2).toInt() and 0xFFFF
                        pc += 4 + size * 2
                        continue
                    }
                    0x0200 -> { // sparse-switch-payload
                        if (pc + 1 >= insnsSize) return false
                        val size = buf.getShort(unitOffset + 2).toInt() and 0xFFFF
                        pc += 2 + size * 4
                        continue
                    }
                    0x0300 -> { // fill-array-data-payload
                        if (pc + 3 >= insnsSize) return false
                        val elementWidth = buf.getShort(unitOffset + 2).toInt() and 0xFFFF
                        val size = buf.getInt(unitOffset + 4)
                        val totalBytes = elementWidth.toLong() * size.toLong()
                        pc += (4L + (totalBytes + 1L) / 2L).toInt()
                        continue
                    }
                }
            }
            // invoke-virtual/super/direct/static/interface (35c) and /range (3rc)
            if (opcode in 0x6E..0x72 || opcode in 0x74..0x78) {
                if (pc + 1 < insnsSize) {
                    val methodRef = buf.getShort(unitOffset + 2).toInt() and 0xFFFF
                    if (methodRef in targetMethodIds) return true
                }
            }
            val length = DALVIK_OP_LENGTHS[opcode].toInt()
            if (length <= 0) return false
            pc += length
        }
        return false
    }

    private fun skipEncodedFields(cursor: UlebCursor, count: Int) {
        repeat(count) {
            cursor.readUleb128() // field_idx_diff
            cursor.readUleb128() // access_flags
        }
    }

    private fun skipEncodedMethods(cursor: UlebCursor, count: Int) {
        repeat(count) {
            cursor.readUleb128() // method_idx_diff
            cursor.readUleb128() // access_flags
            cursor.readUleb128() // code_off
        }
    }

    private fun toDescriptor(className: String): String =
        if (className.startsWith('L') && className.endsWith(';')) className
        else "L${className.replace('.', '/')};"

    private class UlebCursor(private val bytes: ByteArray, var pos: Int) {
        fun readUleb128(): Int {
            var result = 0
            var shift = 0
            while (pos < bytes.size) {
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                if (shift > 28) error("Invalid ULEB128")
            }
            error("Unexpected EOF in ULEB128")
        }
    }

    private class DexTableReader(
        private val dexBytes: ByteArray,
        private val buf: ByteBuffer,
        private val stringIdsSize: Int,
        private val stringIdsOff: Int,
        private val typeIdsSize: Int,
        private val typeIdsOff: Int,
        private val protoIdsSize: Int,
        private val protoIdsOff: Int,
        private val methodIdsSize: Int,
        private val methodIdsOff: Int,
    ) {
        private val stringCache = HashMap<Int, String>()
        private val protoCache = HashMap<Int, String>()

        fun readString(stringIdx: Int): String {
            if (stringIdx !in 0 until stringIdsSize) return ""
            stringCache[stringIdx]?.let { return it }
            val dataOff = buf.getInt(stringIdsOff + stringIdx * 4)
            val cursor = UlebCursor(dexBytes, dataOff)
            val utf16Len = cursor.readUleb128()
            val decoded = decodeMutf8(dexBytes, cursor.pos, utf16Len)
            stringCache[stringIdx] = decoded
            return decoded
        }

        fun readTypeDescriptor(typeIdx: Int): String {
            if (typeIdx !in 0 until typeIdsSize) return ""
            return readString(buf.getInt(typeIdsOff + typeIdx * 4))
        }

        fun readProtoSignature(protoIdx: Int): String {
            if (protoIdx !in 0 until protoIdsSize) return ""
            protoCache[protoIdx]?.let { return it }
            val pOff = protoIdsOff + protoIdx * 12
            val returnTypeIdx = buf.getInt(pOff + 4)
            val paramsOff = buf.getInt(pOff + 8)
            val sig = buildString {
                append('(')
                if (paramsOff != 0) {
                    val size = buf.getInt(paramsOff)
                    for (i in 0 until size) {
                        val tIdx = buf.getShort(paramsOff + 4 + i * 2).toInt() and 0xFFFF
                        append(readTypeDescriptor(tIdx))
                    }
                }
                append(')')
                append(readTypeDescriptor(returnTypeIdx))
            }
            protoCache[protoIdx] = sig
            return sig
        }

        private fun decodeMutf8(bytes: ByteArray, start: Int, utf16Len: Int): String {
            val out = CharArray(utf16Len)
            var s = start
            var o = 0
            while (o < utf16Len && s < bytes.size) {
                val a = bytes[s++].toInt() and 0xFF
                when {
                    a == 0 -> break
                    a < 0x80 -> out[o++] = a.toChar()
                    (a and 0xE0) == 0xC0 -> {
                        if (s >= bytes.size) break
                        val b = bytes[s++].toInt() and 0xFF
                        out[o++] = (((a and 0x1F) shl 6) or (b and 0x3F)).toChar()
                    }
                    (a and 0xF0) == 0xE0 -> {
                        if (s + 1 >= bytes.size) break
                        val b = bytes[s++].toInt() and 0xFF
                        val c = bytes[s++].toInt() and 0xFF
                        out[o++] = (((a and 0x0F) shl 12) or ((b and 0x3F) shl 6) or (c and 0x3F)).toChar()
                    }
                    else -> break
                }
            }
            return String(out, 0, o)
        }
    }

    /** Instruction lengths in 16-bit code units for all Dalvik opcodes 0x00..0xFF. */
    private val DALVIK_OP_LENGTHS = byteArrayOf(
        // 0x00..0x0F
        1, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 1, 1, 1, 1, 1,
        // 0x10..0x1F
        1, 1, 1, 2, 3, 2, 2, 3, 5, 2, 2, 3, 2, 1, 1, 2,
        // 0x20..0x2F
        2, 1, 2, 2, 3, 3, 3, 1, 1, 2, 3, 3, 3, 2, 2, 2,
        // 0x30..0x3F
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1,
        // 0x40..0x4F
        1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0x50..0x5F
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0x60..0x6F
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3,
        // 0x70..0x7F
        3, 3, 3, 1, 3, 3, 3, 3, 3, 1, 1, 1, 1, 1, 1, 1,
        // 0x80..0x8F
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0x90..0x9F
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xA0..0xAF
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xB0..0xBF
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xC0..0xCF
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xD0..0xDF
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xE0..0xEF
        2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xF0..0xFF
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 4, 3, 3, 2, 2,
    )
}
