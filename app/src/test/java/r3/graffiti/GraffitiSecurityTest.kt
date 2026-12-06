package r3.graffiti

import org.junit.Assert.*
import org.junit.Test
import r3.content.BinaryContent
import r3.content.TextContent
import r3.hash.hash256
import r3.io.serialize
import r3.io.toDataInputStream
import r3.net.tcp.TCPNode
import r3.pack.BinaryPack
import r3.pke.ContentKey
import r3.pke.EncryptedMetaKey
import r3.pke.Identity
import r3.pke.Peer
import r3.pke.PeerKey
import r3.source.BinarySource
import r3.source.FileSource
import r3.source.readString
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files

class GraffitiSecurityTest {

	@Test
	fun testCiphertextHashAndTwoTimePadSeparation() {
		val dir = Files.createTempDirectory("graffiti_sec_enc_").toFile()
		try {
			val p2p = GraffitiP2P(dir)
			val alice = Identity("alice-sec-1")
			val bob = Identity("bob-sec-1")
			val plaintext = "Confidential identical message payload!".toByteArray()

			val key1 = p2p.pkeEncrypt(BinaryContent(plaintext, "msg.txt", "txt"), alice, bob.asPeer())
			val key2 = p2p.pkeEncrypt(BinaryContent(plaintext, "msg.txt", "txt"), alice, bob.asPeer())

			val eMeta1 = p2p.getMetaByKey(key1)!!
			val eMeta2 = p2p.getMetaByKey(key2)!!
			val ct1 = File(p2p.contentDir, key1.toString()).readBytes()
			val ct2 = File(p2p.contentDir, key2.toString()).readBytes()

			// 1. contentKey must be SHA-256(ciphertext), NEVER SHA-256(plaintext)
			val plaintextHash = plaintext.hash256()
			assertFalse(eMeta1.contentKey.arr.contentEquals(plaintextHash))
			assertArrayEquals(ct1.hash256(), eMeta1.contentKey.arr)
			assertArrayEquals(ct2.hash256(), eMeta2.contentKey.arr)

			// 2. Randomized keys mean identical plaintexts yield distinct ciphertexts & contentKeys
			assertNotEquals(eMeta1.contentKey, eMeta2.contentKey)
			assertFalse(ct1.contentEquals(ct2))

			// 3. eMeta is randomized & authenticated (not encrypted with the content keystream)
			assertFalse(eMeta1.eMeta.contentEquals(eMeta2.eMeta))
			assertTrue(eMeta1.verify(alice.asPeer(), FileSource(File(p2p.contentDir, key1.toString())), bob))

			// 4. Tampering with eMeta, ePass, my, or contentKey fails verification
			val tamperedMeta = eMeta1.eMeta.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
			assertFalse(
				EncryptedContentMetaData(
					tamperedMeta, eMeta1.author, eMeta1.recipient, eMeta1.my, eMeta1.ePass, eMeta1.contentKey, eMeta1.sign
				).verify(alice.asPeer())
			)
			val tamperedPass = eMeta1.ePass.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
			assertFalse(
				EncryptedContentMetaData(
					eMeta1.eMeta, eMeta1.author, eMeta1.recipient, eMeta1.my, tamperedPass, eMeta1.contentKey, eMeta1.sign
				).verify(alice.asPeer())
			)
			val tamperedMy = bob.dhPublic
			assertFalse(
				EncryptedContentMetaData(
					eMeta1.eMeta, eMeta1.author, eMeta1.recipient, tamperedMy, eMeta1.ePass, eMeta1.contentKey, eMeta1.sign
				).verify(alice.asPeer())
			)
			val tamperedContentKey = ContentKey(eMeta1.contentKey.arr.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })
			assertFalse(
				EncryptedContentMetaData(
					eMeta1.eMeta, eMeta1.author, eMeta1.recipient, eMeta1.my, eMeta1.ePass, tamperedContentKey, eMeta1.sign
				).verify(alice.asPeer())
			)

			// 5. Decryption recovers exact plaintext
			assertEquals("Confidential identical message payload!", p2p.getContent(key1).readString())
		} finally {
			dir.deleteRecursively()
		}
	}

	@Test
	fun testRelayRejectsCorruptedCiphertextWithValidSignature() {
		val dirA = Files.createTempDirectory("graffiti_sec_sender_").toFile()
		val dirRelay = Files.createTempDirectory("graffiti_sec_relay_").toFile()
		try {
			val sender = GraffitiP2P(dirA)
			val relay = GraffitiP2P(dirRelay, relayEnabledAtStartup = true)

			val alice = Identity("alice-relay-test")
			val bob = Identity("bob-relay-test")
			relay.savePeer(alice.asPeer())

			val msgKey = sender.pkeEncrypt(TextContent("Legitimate ciphertext"), alice, bob.asPeer())
			val eMeta = sender.getMetaByKey(msgKey)!!
			val realFile = File(sender.contentDir, msgKey.toString())
			val corruptTmp = File(relay.tmpDir, "corrupt_$msgKey").apply {
				writeBytes(realFile.readBytes().also { it[0] = (it[0].toInt() xor 0xFF).toByte() })
			}

			assertFalse(eMeta.verifyCiphertext(alice.asPeer(), FileSource(corruptTmp)))
			corruptTmp.delete()
		} finally {
			dirA.deleteRecursively()
			dirRelay.deleteRecursively()
		}
	}

	@Test
	fun testUnauthenticatedPeerCannotInvokeProtocolHandlers() {
		val dir = Files.createTempDirectory("graffiti_sec_unauth_").toFile()
		try {
			val p2p = GraffitiP2P(dir)
			ServerSocket(0).use { ss ->
				val port = ss.localPort
				Socket("127.0.0.1", port).use { clientSock ->
					ss.accept().use { serverSock ->
						val node = TCPNode(serverSock, p2p.blockHandler)
						val rogueQuery = QueryMessage(QueryCondition.ALL, QueryCondition.ALL, 0L).serialize()
						p2p.contentHandler(node, rogueQuery, null)
						assertTrue("Unauthenticated node must be closed after sending QueryMessage", node.isClosed())
					}
				}
			}
		} finally {
			dir.deleteRecursively()
		}
	}

	@Test
	fun testPeerResponseCannotPoisonExistingOrUnsolicitedPeers() {
		val dir = Files.createTempDirectory("graffiti_sec_peer_").toFile()
		val p2p = GraffitiP2P(dir)
		try {
			val existing = Identity("existing-peer").asPeer()
			val unsolicited = Identity("unsolicited-peer").asPeer()
			p2p.savePeer(existing)

			p2p.startTCPServer(0)
			val serverPort = p2p.serverPort!!
			val authedNode = p2p.getTCPNode(InetSocketAddress("127.0.0.1", serverPort))
			val deadline = System.currentTimeMillis() + 5_000L
			while (System.currentTimeMillis() < deadline &&
				!p2p.isConnectedToPeer(p2p.serverIdentity.asPeer().key)
			) {
				Thread.sleep(25)
			}
			assertTrue(p2p.isConnectedToPeer(p2p.serverIdentity.asPeer().key))

			// Send unsolicited PeerResponseMessage
			val respBytes = PeerResponseMessage(listOf(unsolicited)).serialize()
			p2p.contentHandler(authedNode, respBytes, null)
			assertNull("Unsolicited peer must not be saved", p2p.getPeerByKey(unsolicited.key))
			assertEquals(existing, p2p.getPeerByKey(existing.key))

			authedNode.close()
		} finally {
			p2p.shutdown()
			dir.deleteRecursively()
		}
	}

	@Test
	fun testEncryptedHandshakeAndP2PMessageDelivery() {
		val dirA = Files.createTempDirectory("graffiti_sec_p2p_a_").toFile()
		val dirB = Files.createTempDirectory("graffiti_sec_p2p_b_").toFile()
		val p2pA = GraffitiP2P(dirA)
		val p2pB = GraffitiP2P(dirB)
		try {
			p2pA.startTCPServer(0)
			val portA = p2pA.serverPort!!

			val alice = p2pA.createIdentity("alice-e2e-p2p")
			val bob = p2pB.createIdentity("bob-e2e-p2p")
			val msgKey = p2pA.pkeEncrypt(TextContent("Encrypted transport + E2E message"), alice, bob.asPeer())

			val nodeToA = p2pB.getTCPNode(InetSocketAddress("127.0.0.1", portA))
			val deadline = System.currentTimeMillis() + 8_000L
			while (System.currentTimeMillis() < deadline && !p2pB.hasContent(msgKey)) {
				Thread.sleep(50)
			}

			assertNotNull("TX cipher must be active after handshake", nodeToA.txCipher)
			assertNotNull("RX cipher must be active after handshake", nodeToA.rxCipher)
			assertTrue("Bob should receive and verify message over encrypted transport", p2pB.hasContent(msgKey))
			assertEquals("Encrypted transport + E2E message", p2pB.getContent(msgKey).readString())
			nodeToA.close()
		} finally {
			p2pA.shutdown()
			p2pB.shutdown()
			dirA.deleteRecursively()
			dirB.deleteRecursively()
		}
	}

	@Test
	fun testPortableImportRejectsTamperedContent() {
		val dirA = Files.createTempDirectory("graffiti_sec_imp_a_").toFile()
		val dirB = Files.createTempDirectory("graffiti_sec_imp_b_").toFile()
		try {
			val p2pA = GraffitiP2P(dirA)
			val p2pB = GraffitiP2P(dirB)
			val alice = p2pA.createIdentity("alice-import")
			val bob = p2pB.createIdentity("bob-import")
			p2pA.savePeer(bob.asPeer())

			val msgKey = p2pA.pkeEncrypt(TextContent("Valid message"), alice, bob.asPeer())
			val exportFile = File(dirA, "valid.pmsg")
			assertEquals(1, p2pA.exportMessages(listOf(msgKey), exportFile))

			// Rebuild a tampered .pmsg with modified content bytes
			val origEntries = BinaryPack.open(FileSource(exportFile)).toList()
			val tamperedItems = origEntries.map { entry ->
				if (entry.path.startsWith("content/")) {
					val bad = entry.createInputStream().use { it.readBytes() }.also {
						it[0] = (it[0].toInt() xor 0xFF).toByte()
					}
					BinaryContent(bad, entry.path, entry.ext)
				} else {
					entry
				}
			}
			val tamperedPack = File(dirA, "tampered.pmsg")
			BinaryPack.create(tamperedItems, r3.source.FileSink(tamperedPack, append = false))

			val res = p2pB.importPack(FileSource(tamperedPack))
			assertEquals(0, res.importedMessages)
			assertFalse(p2pB.hasContent(msgKey))
			assertNull(p2pB.getMetaByKey(msgKey))
		} finally {
			dirA.deleteRecursively()
			dirB.deleteRecursively()
		}
	}

	@Test
	fun encryptedPackUsesSaltedPbkdf2AndRejectsWrongPassword() {
		val dir = java.nio.file.Files.createTempDirectory("epack-sec-test").toFile()
		try {
			val epackFile = File(dir, "test.epack")
			val item = BinaryContent("Salted EPK2 payload".toByteArray(), "note.txt", "txt")
			r3.pack.EncryptedPack.create(
				listOf(item),
				"strong-alpha-pass",
				r3.source.FileSink(epackFile, append = false)
			)

			assertTrue(r3.pack.EncryptedPack.isEncryptedPack(FileSource(epackFile)))

			r3.pack.EncryptedPack.open(FileSource(epackFile), "strong-alpha-pass").use { opened ->
				val entry = opened.firstOrNull { it.path == "note.txt" }
				assertNotNull(entry)
				assertEquals("Salted EPK2 payload", entry!!.createInputStream().use { it.readBytes().decodeToString() })
			}

			val err = assertThrows(r3.pack.InvalidPackPasswordException::class.java) {
				r3.pack.EncryptedPack.open(FileSource(epackFile), "wrong-pass")
			}
			assertEquals("INVALID_PASSWORD", err.message)
		} finally {
			dir.deleteRecursively()
		}
	}
}
