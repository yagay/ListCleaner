package com.yagay.ListCleaner.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RoleDexResolverTest {
    @Test
    fun extractsRoleNameFromToString() {
        assertEquals(
            "android.app.role.BROWSER",
            RoleDexResolver.extractRoleNameFromToString(
                "Role{mName='android.app.role.BROWSER', mAllowBypassingQualification=false, mBehavior=null}"
            ),
        )
        assertEquals(
            "android.app.role.CALL_SCREENING",
            RoleDexResolver.extractRoleNameFromToString("Role{mName='android.app.role.CALL_SCREENING'}"),
        )
        assertNull(RoleDexResolver.extractRoleNameFromToString("Role{other='x'}"))
        assertNull(RoleDexResolver.extractRoleNameFromToString(null))
    }

    @Test
    fun findsQualifyingMethodIgnoringDecoyMethod() {
        val dex = buildSyntheticRoleDex()
        val match = RoleDexResolver.findInDexBytes(
            dexBytes = dex,
            roleDescriptor = "Lo5/r;",
            candidateMethodNames = setOf("d", "k"),
            behaviorDescriptor = "Lo5/s;",
            behaviorProto = "(Lo5/r;Landroid/os/UserHandle;Landroid/content/Context;)Ljava/util/List;",
        )
        assertEquals("k", match)
    }

    @Test
    fun returnsNullWhenBehaviorDescriptorDoesNotMatch() {
        val dex = buildSyntheticRoleDex()
        val match = RoleDexResolver.findInDexBytes(
            dexBytes = dex,
            roleDescriptor = "Lo5/r;",
            candidateMethodNames = setOf("d", "k"),
            behaviorDescriptor = "Lo5/other;",
            behaviorProto = "(Lo5/r;Landroid/os/UserHandle;Landroid/content/Context;)Ljava/util/List;",
        )
        assertNull(match)
    }

    /**
     * Builds a minimal valid DEX with:
     * - `Lo5/s;.getDefaultHoldersAsUser(Lo5/r;UserHandle,Context):List`
     * - `Lo5/s;.getQualifyingPackagesAsUser(Lo5/r;UserHandle,Context):List`
     * - `Lo5/r;.d(UserHandle,Context):List` -> invokes `getDefaultHoldersAsUser`
     * - `Lo5/r;.k(UserHandle,Context):List` -> includes a packed-switch-payload decoy, then invokes `getQualifyingPackagesAsUser`
     */
    private fun buildSyntheticRoleDex(): ByteArray {
        val strings = listOf(
            "Landroid/content/Context;", // 0
            "Landroid/os/UserHandle;", // 1
            "Ljava/util/List;", // 2
            "Lo5/r;", // 3
            "Lo5/s;", // 4
            "d", // 5
            "getDefaultHoldersAsUser", // 6
            "getQualifyingPackagesAsUser", // 7
            "k", // 8
        )
        val types = listOf(0, 1, 2, 3, 4) // indices into strings
        val data = ByteArrayOutputStream()
        val stringDataOffs = IntArray(strings.size)

        // Reserve header + table areas in a fixed layout starting at dataBase.
        val stringIdsOff = 0x70
        val typeIdsOff = stringIdsOff + strings.size * 4
        val protoIdsOff = typeIdsOff + types.size * 4
        val protoCount = 2 // (UH,Ctx)List and (Role,UH,Ctx)List
        val methodIdsOff = protoIdsOff + protoCount * 12
        val methodCount = 4
        val classDefsOff = methodIdsOff + methodCount * 8
        val dataBase = classDefsOff + 32

        fun curOff() = dataBase + data.size()
        fun align4() {
            while (curOff() % 4 != 0) data.write(0)
        }
        fun writeUleb(v: Int) {
            var value = v
            do {
                var b = value and 0x7F
                value = value ushr 7
                if (value != 0) b = b or 0x80
                data.write(b)
            } while (value != 0)
        }
        fun writeIntLE(v: Int) {
            data.write(v and 0xFF)
            data.write((v ushr 8) and 0xFF)
            data.write((v ushr 16) and 0xFF)
            data.write((v ushr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            data.write(v and 0xFF)
            data.write((v ushr 8) and 0xFF)
        }

        strings.forEachIndexed { idx, s ->
            stringDataOffs[idx] = curOff()
            writeUleb(s.length)
            data.write(s.toByteArray(Charsets.UTF_8))
            data.write(0)
        }

        // type_lists for protos
        align4()
        val proto0ParamsOff = curOff() // (UserHandle, Context)
        writeIntLE(2)
        writeShortLE(1)
        writeShortLE(0)

        align4()
        val proto1ParamsOff = curOff() // (Lo5/r;, UserHandle, Context)
        writeIntLE(3)
        writeShortLE(3)
        writeShortLE(1)
        writeShortLE(0)

        // code_item for d(): invokes method 0 (Lo5/s;.getDefaultHoldersAsUser), returns null
        align4()
        val codeDOff = curOff()
        writeShortLE(4); writeShortLE(3); writeShortLE(4); writeShortLE(0)
        writeIntLE(0) // debug
        writeIntLE(4) // insns_size in 16-bit code units
        writeShortLE(0x4072); writeShortLE(0); writeShortLE(0) // invoke-interface method@0
        writeShortLE(0x000E) // return-void

        // code_item for k(): contains a packed-switch-payload (0x0100, size=1) whose data happens
        // to hold 0x0072/0x0001, then invokes method 1 (Lo5/s;.getQualifyingPackagesAsUser)
        align4()
        val codeKOff = curOff()
        writeShortLE(4); writeShortLE(3); writeShortLE(4); writeShortLE(0)
        writeIntLE(0) // debug
        writeIntLE(12) // insns_size
        writeShortLE(0x0028 or (7 shl 8)) // goto +7 (skips 6-unit payload at pc=1)
        // packed-switch-payload at pc=1 (size = 1 -> 4 + 1*2 = 6 units)
        writeShortLE(0x0100); writeShortLE(1); writeShortLE(0); writeShortLE(0)
        writeShortLE(0x0072); writeShortLE(0x0000)
        // pc=7: invoke-interface method@1
        writeShortLE(0x4072); writeShortLE(1); writeShortLE(0)
        // pc=10..11: nop, return-void
        writeShortLE(0x0000); writeShortLE(0x000E)

        // class_data_item for Lo5/r;
        val classDataOff = curOff()
        writeUleb(0) // static fields
        writeUleb(0) // instance fields
        writeUleb(0) // direct methods
        writeUleb(2) // virtual methods
        // method 2: d
        writeUleb(2); writeUleb(1); writeUleb(codeDOff)
        // method 3: k (diff=1)
        writeUleb(1); writeUleb(1); writeUleb(codeKOff)

        val totalSize = dataBase + data.size()
        val bytes = ByteArray(totalSize)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        "dex\n039\u0000".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        buf.putInt(0x20, totalSize)
        buf.putInt(0x24, 0x70)
        buf.putInt(0x28, 0x12345678)
        buf.putInt(0x38, strings.size); buf.putInt(0x3C, stringIdsOff)
        buf.putInt(0x40, types.size); buf.putInt(0x44, typeIdsOff)
        buf.putInt(0x48, protoCount); buf.putInt(0x4C, protoIdsOff)
        buf.putInt(0x58, methodCount); buf.putInt(0x5C, methodIdsOff)
        buf.putInt(0x60, 1); buf.putInt(0x64, classDefsOff)
        buf.putInt(0x68, data.size()); buf.putInt(0x6C, dataBase)

        stringDataOffs.forEachIndexed { idx, off -> buf.putInt(stringIdsOff + idx * 4, off) }
        types.forEachIndexed { idx, strIdx -> buf.putInt(typeIdsOff + idx * 4, strIdx) }

        // proto 0: (UserHandle, Context) -> List
        buf.putInt(protoIdsOff, 2); buf.putInt(protoIdsOff + 4, 2); buf.putInt(protoIdsOff + 8, proto0ParamsOff)
        // proto 1: (Lo5/r;, UserHandle, Context) -> List
        buf.putInt(protoIdsOff + 12, 2); buf.putInt(protoIdsOff + 16, 2); buf.putInt(protoIdsOff + 20, proto1ParamsOff)

        // method 0: Lo5/s;.getDefaultHoldersAsUser (proto 1)
        buf.putShort(methodIdsOff, 4); buf.putShort(methodIdsOff + 2, 1); buf.putInt(methodIdsOff + 4, 6)
        // method 1: Lo5/s;.getQualifyingPackagesAsUser (proto 1)
        buf.putShort(methodIdsOff + 8, 4); buf.putShort(methodIdsOff + 10, 1); buf.putInt(methodIdsOff + 12, 7)
        // method 2: Lo5/r;.d (proto 0)
        buf.putShort(methodIdsOff + 16, 3); buf.putShort(methodIdsOff + 18, 0); buf.putInt(methodIdsOff + 20, 5)
        // method 3: Lo5/r;.k (proto 0)
        buf.putShort(methodIdsOff + 24, 3); buf.putShort(methodIdsOff + 26, 0); buf.putInt(methodIdsOff + 28, 8)

        // class_def 0: Lo5/r;
        buf.putInt(classDefsOff, 3)
        buf.putInt(classDefsOff + 24, classDataOff)

        data.toByteArray().copyInto(bytes, dataBase)
        return bytes
    }
}
