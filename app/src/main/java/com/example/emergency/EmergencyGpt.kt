// Copyright (c) 2018, Rene Lergner - @Heathcliff74xda
//
// Permission is hereby granted, free of charge, to any person obtaining a
// copy of this software and associated documentation files (the "Software"),
// to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense,
// and/or sell copies of the Software, and to permit persons to whom the
// Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
// FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
// DEALINGS IN THE SOFTWARE.

package com.example.emergency

import com.example.protocol.ByteOperations
import com.example.protocol.WPinternalsException

/**
 * Ported from `GPT.cs` (`WPinternals.Partition`).
 */
class EmergencyPartition(
    var name: String = "",
    var partitionTypeGuid: ByteArray = ByteArray(0x10),
    var partitionGuid: ByteArray = ByteArray(0x10),
    var attributes: ULong = 0uL,
    firstSector: ULong = 0uL,
    lastSector: ULong = 0uL
) {
    private var _sizeInSectors: ULong = 0uL
    private var _firstSector: ULong = firstSector
    private var _lastSector: ULong = lastSector

    /** Original C#: `Partition.SizeInSectors` */
    var sizeInSectors: ULong
        get() = if (_sizeInSectors != 0uL) _sizeInSectors else (_lastSector - _firstSector + 1uL)
        set(value) {
            _sizeInSectors = value
            if (_firstSector != 0uL) {
                _lastSector = _firstSector + _sizeInSectors - 1uL
            }
        }

    /** Original C#: `Partition.FirstSector` */
    var firstSector: ULong
        get() = _firstSector
        set(value) {
            _firstSector = value
            if (_sizeInSectors != 0uL) {
                _lastSector = _firstSector + _sizeInSectors - 1uL
            }
        }

    /** Original C#: `Partition.LastSector` */
    var lastSector: ULong
        get() = _lastSector
        set(value) {
            _lastSector = value
            _sizeInSectors = 0uL
        }

    val firstSectorAsString: String get() = "0x${firstSector.toString(16).uppercase().padStart(16, '0')}"
    val lastSectorAsString: String get() = "0x${lastSector.toString(16).uppercase().padStart(16, '0')}"
    val attributesAsString: String get() = "0x${attributes.toString(16).uppercase().padStart(16, '0')}"
}

/**
 * Ported from `GPT.cs` (`WPinternals.GPT`).
 *
 * Parses `"EFI PART"` GPT buffers, locates partitions, rebuilds partition table CRCs
 * (header CRC32 at `HeaderOffset + 0x10`, table CRC32 at `HeaderOffset + 0x58`),
 * and implements `RestoreBackupPartitions()` (enforcing the `0xF400` V1 programmer limit).
 */
class EmergencyGpt(
    gptBuffer: ByteArray
) {
    private var buffer: ByteArray = gptBuffer.copyOf()
    val headerOffset: Int
    val headerSize: Int
    private var tableOffset: Int
    private var tableSize: Int
    private val partitionEntrySize: Int
    private val maxPartitions: Int
    val firstUsableSector: ULong
    val lastUsableSector: ULong
    var hasChanged: Boolean = false
        private set

    val partitions: MutableList<EmergencyPartition> = mutableListOf()

    init {
        val tempHeaderOffset = ByteOperations.findAscii(buffer, "EFI PART")
            ?: throw WPinternalsException(
                "Bad GPT",
                "The GPT read isn't valid. Couldn't find the text \"EFI PART\"."
            )

        headerOffset = tempHeaderOffset
        headerSize = ByteOperations.readUInt32(buffer, headerOffset + 0x0C).toInt()
        tableOffset = headerOffset + 0x200
        firstUsableSector = ByteOperations.readUInt64(buffer, headerOffset + 0x28)
        lastUsableSector = ByteOperations.readUInt64(buffer, headerOffset + 0x30)
        maxPartitions = ByteOperations.readUInt32(buffer, headerOffset + 0x50).toInt()
        partitionEntrySize = ByteOperations.readUInt32(buffer, headerOffset + 0x54).toInt()
        tableSize = maxPartitions * partitionEntrySize

        if (tableOffset + tableSize > buffer.size) {
            throw WPinternalsException(
                "Bad GPT",
                "The GPT read isn't valid. The sizes defined in the GPT header exceed the provided GPT size."
            )
        }

        var partitionOffset = tableOffset
        while (partitionOffset < tableOffset + tableSize) {
            val name = ByteOperations.readUnicodeString(buffer, partitionOffset + 0x38, 0x48)
                .trimEnd('\u0000', ' ')
            if (name.isEmpty()) {
                break
            }

            partitions.add(
                EmergencyPartition(
                    name = name,
                    firstSector = ByteOperations.readUInt64(buffer, partitionOffset + 0x20),
                    lastSector = ByteOperations.readUInt64(buffer, partitionOffset + 0x28),
                    partitionTypeGuid = ByteOperations.readGuidBytes(buffer, partitionOffset + 0x00),
                    partitionGuid = ByteOperations.readGuidBytes(buffer, partitionOffset + 0x10),
                    attributes = ByteOperations.readUInt64(buffer, partitionOffset + 0x30)
                )
            )
            partitionOffset += partitionEntrySize
        }

        hasChanged = false
    }

    /**
     * Original C#: `GPT.GetPartition(string Name)` in `GPT.cs`
     */
    fun getPartition(name: String): EmergencyPartition? {
        return partitions.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    /**
     * Original C#: `GPT.InsertHack()` in `GPT.cs`
     */
    fun insertHack(): ByteArray {
        var hackPartition = partitions.firstOrNull { it.name == "HACK" }
        val sbl1 = partitions.firstOrNull { it.name == "SBL1" }
        val sbl2 = partitions.firstOrNull { it.name == "SBL2" }

        if (sbl1 == null || sbl2 == null) {
            throw WPinternalsException(
                "Bad GPT",
                "Can't patch GPT for the Secure Boot hack for Spec A devices. The provided GPT does not include a SBL1 and/or SBL2 partition."
            )
        }

        if (hackPartition == null) {
            hackPartition = EmergencyPartition(
                name = "HACK",
                attributes = sbl2.attributes,
                firstSector = sbl1.lastSector,
                lastSector = sbl1.lastSector,
                partitionTypeGuid = sbl2.partitionTypeGuid.copyOf(),
                partitionGuid = sbl2.partitionGuid.copyOf()
            )
            partitions.add(hackPartition)
            sbl1.lastSector -= 1uL
            sbl2.partitionTypeGuid = ByteArray(0x10) { 0x74 }
            sbl2.partitionGuid = ByteArray(0x10) { 0x74 }
        }

        hasChanged = true
        return rebuild()
    }

    /**
     * Original C#: `GPT.RemoveHack()` in `GPT.cs`
     */
    fun removeHack(): ByteArray {
        val hackPartition = partitions.firstOrNull { it.name == "HACK" }
        val sbl1 = partitions.firstOrNull { it.name == "SBL1" }
        val sbl2 = partitions.firstOrNull { it.name == "SBL2" }

        if (sbl1 == null || sbl2 == null) {
            throw WPinternalsException(
                "Bad GPT",
                "Can't un-patch GPT for the Secure Boot hack for Spec A devices. The provided GPT does not include a SBL1 and/or SBL2 partition."
            )
        }

        if (hackPartition != null) {
            sbl2.partitionTypeGuid = hackPartition.partitionTypeGuid.copyOf()
            sbl2.partitionGuid = hackPartition.partitionGuid.copyOf()
            partitions.remove(hackPartition)
            sbl1.lastSector += 1uL
        }

        hasChanged = true
        return rebuild()
    }

    /**
     * Original C#: `GPT.Rebuild()` in `GPT.cs`
     */
    fun rebuild(): ByteArray {
        buffer.fill(0, tableOffset, tableOffset + tableSize)

        var partitionOffset = tableOffset
        for (currentPartition in partitions) {
            ByteOperations.writeGuidBytes(buffer, partitionOffset + 0x00, currentPartition.partitionTypeGuid)
            ByteOperations.writeGuidBytes(buffer, partitionOffset + 0x10, currentPartition.partitionGuid)
            ByteOperations.writeUInt64(buffer, partitionOffset + 0x20, currentPartition.firstSector)
            ByteOperations.writeUInt64(buffer, partitionOffset + 0x28, currentPartition.lastSector)
            ByteOperations.writeUInt64(buffer, partitionOffset + 0x30, currentPartition.attributes)
            ByteOperations.writeUnicodeString(buffer, partitionOffset + 0x38, currentPartition.name, 0x48)

            partitionOffset += partitionEntrySize
        }

        ByteOperations.writeUInt32(buffer, headerOffset + 0x58, ByteOperations.crc32(buffer, tableOffset, tableSize))
        ByteOperations.writeUInt32(buffer, headerOffset + 0x10, 0u)
        ByteOperations.writeUInt32(buffer, headerOffset + 0x10, ByteOperations.crc32(buffer, headerOffset, headerSize))

        return buffer.copyOf()
    }

    /**
     * Original C#: `GPT.RestoreBackupPartitions()` in `GPT.cs`
     * Swaps swapped primary/BACKUP partitions for SBL1..WINSECAPP so start sectors remain within
     * the Lumia V1 programmer's `0xF400` sector ceiling.
     */
    fun restoreBackupPartitions() {
        val names = listOf("SBL1", "SBL2", "SBL3", "UEFI", "TZ", "RPM", "WINSECAPP")
        for (revisePartitionName in names) {
            val revisePartition = getPartition(revisePartitionName) ?: continue
            val reviseBackupPartition = getPartition("BACKUP_$revisePartitionName")
            if (reviseBackupPartition != null && revisePartition.firstSector > reviseBackupPartition.firstSector) {
                val originalFirstSector = revisePartition.firstSector
                val originalLastSector = revisePartition.lastSector
                revisePartition.firstSector = reviseBackupPartition.firstSector
                revisePartition.lastSector = reviseBackupPartition.lastSector
                reviseBackupPartition.firstSector = originalFirstSector
                reviseBackupPartition.lastSector = originalLastSector
                hasChanged = true
            }

            if (revisePartition.lastSector >= 0xF400uL) {
                throw WPinternalsException(
                    "Unsupported partition layout!",
                    "The last sector of $revisePartitionName (0x${revisePartition.lastSector.toString(16)}) exceeds the 0xF400 threshold expected for V1 emergency programmers."
                )
            }
        }
    }

    fun rawBytes(): ByteArray = buffer.copyOf()
}
