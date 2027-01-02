package io.github.vipemee.pond

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.concurrent.thread

/** The real client against a local HTTPS server that signs in "ann@example.org", whose id is "ann 7". */
class MurenaCloudTest {
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val http = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        .let { OkHttpClient.Builder().sslSocketFactory(it.sslSocketFactory(), it.trustManager).build() }
    private var user = answer("ann 7")
    private val asked = java.util.Collections.synchronizedList(ArrayList<String>())
    private val logged = ArrayList<String>()

    private fun answer(id: String) = MockResponse().setBody("""{"ocs":{"meta":{"status":"ok"},"data":{"id":"$id"}}}""")

    private val server = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.add("${request.method} ${request.path}")
                return if ("cloud/user" in request.path!!) user
                else if (request.method == "PROPFIND") MockResponse().setResponseCode(if ("ann%207" in request.path!!) 207 else 404)
                else MockResponse().setBody("content")
            }
        }
        start()
    }

    init {
        PondLog.sink = { _, message -> synchronized(logged) { logged.add(message) } }
    }

    @After fun close() {
        PondLog.sink = { _, _ -> }
        server.shutdown()
    }

    private fun cloud(login: String = "ann@example.org") = MurenaCloud(
        "https://localhost:${server.port}", login, "secret", Confinement("Pond") { emptyList() }, { 5000L }, "test", http,
    )
    private val file = "Pond/g/config.bin"
    private fun get(user: String) = "GET /remote.php/dav/files/$user/$file"
    private val question = "GET /ocs/v2.php/cloud/user?format=json"

    @Test fun filesAreUnderTheIdNotTheSignInName() {
        val cloud = cloud()
        assertNull(cloud.knownUserId)
        assertEquals("content", String(cloud.get(file)))
        cloud.get(file)
        assertEquals(listOf(question, get("ann%207"), get("ann%207")), asked)
        assertEquals("ann 7", cloud.knownUserId)
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("ann@example.org:secret".toByteArray()), server.takeRequest().getHeader("Authorization"))
        assertTrue(logged.toString(), logged.none { "ann" in it })
    }

    @Test fun anIdFoundEarlierIsNotAskedAgain() {
        val cloud = cloud().apply { knownUserId = "ann 7" }
        cloud.get(file)
        assertEquals("ann 7", cloud.userId())
        assertEquals(listOf(get("ann%207")), asked)
    }

    @Test fun severalThreadsAskOnce() {
        val cloud = cloud()
        List(6) { thread { cloud.get(file) } }.forEach { it.join() }
        assertEquals(1, asked.count { it == question })
        assertEquals(6, asked.count { it == get("ann%207") })
    }

    @Test fun aServerThatDoesNotTellGetsTheSignInNameAsBefore() {
        for (silent in listOf(MockResponse().setResponseCode(404), MockResponse().setResponseCode(403), MockResponse().setBody("<html>"))) {
            asked.clear()
            user = silent
            val cloud = cloud()
            cloud.get(file)
            cloud.get(file)
            assertNull(cloud.knownUserId)
            assertEquals(listOf(question, get("ann@example.org"), get("ann@example.org")), asked)
        }
    }

    @Test fun afterAFailureItIsAskedAgain() {
        val cloud = cloud()
        for (failure in listOf(MockResponse().setResponseCode(503), MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))) {
            user = failure
            assertThrows(IOException::class.java) { cloud.get(file) }
        }
        assertTrue("nothing asked under a guess", asked.none { "dav" in it })
        user = answer("ann 7")
        cloud.get(file)
        assertEquals(get("ann%207"), asked.last())
    }

    @Test fun anIdCannotLeadElsewhere() {
        for (bad in listOf("..", ".", "", "a/b", "../../index.php", "a\\\\b", "a\\nb", "x".repeat(300))) {
            asked.clear()
            user = answer(bad)
            val cloud = cloud().apply { knownUserId = bad.replace("\\n", "\n").replace("\\\\", "\\") }
            assertNull(bad, cloud.knownUserId)
            cloud.get(file)
            assertEquals(bad, get("ann@example.org"), asked.last())
        }
        user = answer("%2e%2e?x=#y")
        cloud().get(file)
        assertEquals(get("%252e%252e%3Fx=%23y"), asked.last())
        // Nor can the sign-in name, which comes from the server too.
        user = MockResponse().setResponseCode(404)
        assertThrows(IOException::class.java) { cloud("..").get(file) }
        assertEquals(question, asked.last())
    }

    /** The server knows the account by its id only: under the name nothing is found, which says nothing of the groups. */
    @Test fun anAccountTheServerDoesNotShowIsNotAnEmptyOne() {
        cloud().checkAccount()
        assertEquals("PROPFIND /remote.php/dav/files/ann%207", asked.last())
        user = MockResponse().setResponseCode(403)
        assertTrue(cloud().list("Pond/g").isEmpty())
        assertThrows(IOException::class.java) { cloud().checkAccount() }
    }

    @Test fun theGuardComesBeforeAnyRequest() {
        assertThrows(SecurityException::class.java) { cloud().get("Documents/x") }
        assertTrue(asked.isEmpty())
    }

    private fun notes(writable: Boolean = false, folder: String = "Notes") = MurenaCloud(
        "https://localhost:${server.port}", "ann@example.org", "secret",
        Confinement("Pond", { listOf("Notes/shared") }) { listOf(Confinement.Folder(folder, writable)) }, { 5000L }, "test", http,
    ).apply { knownUserId = "ann 7" }

    @Test fun aReadOnlyFolderIsReadAndNeverChanged() {
        val cloud = notes()
        assertEquals("content", String(cloud.get("Notes/sub/a b.md")))
        assertEquals("GET /remote.php/dav/files/ann%207/Notes/sub/a%20b.md", asked.last())
        asked.clear()
        // "Notes/shared" is also a mount: the read-only folder wins.
        for (path in listOf("Notes", "Notes/a.md", "Notes/shared/a.md")) {
            assertThrows(path, SecurityException::class.java) { cloud.put(path, ByteArray(1)) }
            assertThrows(path, SecurityException::class.java) { cloud.putIf(path, ByteArray(1), null) }
            assertThrows(path, SecurityException::class.java) { cloud.mkdir(path) }
            assertThrows(path, SecurityException::class.java) { cloud.delete(path) }
            assertThrows(path, SecurityException::class.java) { cloud.move(path, "Pond/trash") }
            assertThrows(path, SecurityException::class.java) { cloud.move("Pond/a", path) }
            assertThrows(path, SecurityException::class.java) { cloud.share(path, "bob", "") }
        }
        assertTrue(asked.toString(), asked.isEmpty())
        cloud.put("Pond/a", ByteArray(1))
        assertEquals("PUT /remote.php/dav/files/ann%207/Pond/a", asked.last())
    }

    @Test fun anotherFolderIsExactAndNeverTheRoot() {
        notes(writable = true).put("Notes/a.md", ByteArray(1))
        asked.clear()
        for (path in listOf("Notes2/a.md", "notes/a.md", "Notes/../Documents/a", "Documents/a")) {
            assertThrows(path, SecurityException::class.java) { notes(writable = true).get(path) }
        }
        for (folder in listOf("", "/", "..", "a//b", "Documents/..")) {
            assertThrows(folder, SecurityException::class.java) { notes(folder = folder).get("Documents/a") }
        }
        assertTrue(asked.isEmpty())
        // Declaring the root again cannot make it read-only, nor anything in it.
        notes(folder = "Pond/x").put("Pond/x/a", ByteArray(1))
    }

    @Test fun aListingGivesTheServerDate() {
        val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/f/a.md</d:href><d:propstat><d:prop>
            <d:getlastmodified>Sun, 06 Nov 1994 08:49:37 GMT</d:getlastmodified><d:getetag>&quot;e1&quot;</d:getetag>
            </d:prop></d:propstat></d:response><d:response><d:href>/f/b.md</d:href></d:response></d:multistatus>"""
        val list = MurenaCloud.parseList(xml, 1)
        assertEquals(listOf(784111777000L, 0L), list.map { it.modified })
        assertEquals("e1", list.first().tag)
    }

    @Test fun aRedirectIsNotFollowed() {
        user = MockResponse().setResponseCode(302).setHeader("Location", "https://localhost:${server.port}/elsewhere")
        cloud().get(file)
        assertFalse(asked.any { "elsewhere" in it })
    }

    /** Answers to PROPFIND by path, and to the others by header. */
    private fun answering(owner: (path: String) -> String?, put: (RecordedRequest) -> MockResponse = { MockResponse() }) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                "cloud/user" in request.path!! -> user
                request.method == "PROPFIND" -> owner(request.path!!.substringAfter("ann%207/"))
                    ?.let { MockResponse().setResponseCode(207).setBody("<d:multistatus><d:response><d:prop>$it</d:prop></d:response></d:multistatus>") }
                    ?: MockResponse().setResponseCode(404)
                else -> put(request)
            }
        }
    }

    @Test fun onlyAFolderOfOnesOwnSharedWithNobodyIsAccepted() {
        val mine = "<oc:owner-id>ann 7</oc:owner-id><oc:share-types/>"
        val asked = ArrayList<String>()
        fun check(answers: Map<String, String?>) {
            asked.clear()
            answering({ asked.add(it); answers[it] })
            cloud().checkOwn("Pond/backup/a.json")
        }
        check(emptyMap())
        check(mapOf("Pond" to mine))
        check(mapOf("Pond" to mine, "Pond/backup" to mine, "Pond/backup/a.json" to mine))
        assertEquals(listOf("Pond", "Pond/backup", "Pond/backup/a.json"), asked)
        val others = "<oc:owner-id>eve</oc:owner-id><oc:share-types/>"
        val shared = "<oc:owner-id>ann 7</oc:owner-id><oc:share-types><oc:share-type>3</oc:share-type></oc:share-types>"
        for (bad in listOf(others, shared, "<oc:share-types/>", "")) {
            assertThrows(Cloud.NotOwn::class.java) { check(mapOf("Pond" to bad)) }
            assertThrows(Cloud.NotOwn::class.java) { check(mapOf("Pond" to mine, "Pond/backup" to bad)) }
            assertThrows(Cloud.NotOwn::class.java) { check(mapOf("Pond" to mine, "Pond/backup" to mine, "Pond/backup/a.json" to bad)) }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = if ("cloud/user" in request.path!!) user else MockResponse().setResponseCode(503)
        }
        assertThrows(IOException::class.java) { cloud().checkOwn("Pond/backup/a.json") }
    }

    @Test fun aMoveNamesBothEndsAndReplacesNothing() {
        val seen = ArrayList<String>()
        var code = 201
        answering({ null }, { request ->
            seen.add("${request.method} ${request.getHeader("Destination")} ${request.getHeader("Overwrite")}")
            MockResponse().setResponseCode(code)
        })
        val cloud = cloud()
        cloud.move(file, "Pond/trash/a b")
        assertEquals("MOVE https://localhost:${server.port}/remote.php/dav/files/ann%207/Pond/trash/a%20b F", seen.single())
        code = 412
        assertThrows(Cloud.Changed::class.java) { cloud.move(file, "Pond/b") }
        code = 409
        assertThrows(Cloud.NotFound::class.java) { cloud.move(file, "Pond/b") }
        code = 500
        assertThrows(IOException::class.java) { cloud.move(file, "Pond/b") }
        seen.clear()
        assertThrows(SecurityException::class.java) { cloud.move(file, "Documents/a") }
        assertThrows(SecurityException::class.java) { cloud.move("Documents/a", file) }
        assertTrue(seen.isEmpty())
    }

    @Test fun theSharesOfAGroupFolderAreListedAndChanged() {
        val seen = ArrayList<String>()
        val folder = "Pond/0123456789abcdef0123456789abcdef"
        val id = folder.substringAfter('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                if ("cloud/user" in path) return user
                seen.add("${request.method} ${path.substringAfter("/v1/")} ${request.body.readUtf8()}".trim())
                val share = { n: Int, more: String -> """{"id":"$n","share_type":0,"share_with":"bob$n",$more}""" }
                val data = when {
                    request.method == "PUT" -> "{}"
                    "shared_with_me" in path -> "[" + share(1, """"item_type":"folder","path":"/$id","file_target":"/$id","uid_owner":"bob","uid_file_owner":"alice","note":"n"""") + "]"
                    else -> "[" + share(1, """"permissions":31""") + "," + share(2, """"permissions":15""") + """,{"id":"3","share_type":3,"permissions":1}]"""
                }
                return MockResponse().setBody("""{"ocs":{"meta":{"status":"ok"},"data":$data}}""")
            }
        }
        val cloud = cloud()
        assertEquals(listOf("1 bob1 true", "2 bob2 false"), cloud.given(folder).map { "${it.id} ${it.with} ${it.canShare}" })
        cloud.allowSharing(2, true)
        cloud.allowSharing(1, false)
        assertEquals(listOf("PUT shares/2?format=json permissions=31", "PUT shares/1?format=json permissions=15"), seen.drop(1))
        assertTrue(seen[0], seen[0].startsWith("GET shares?format=json&path=") && seen[0].endsWith("&reshares=true"))
        assertEquals("bob for alice", cloud.received().single().let { "${it.owner} for ${it.holder}" })
        assertThrows(SecurityException::class.java) { cloud.given("Documents") }
    }

    @Test fun aFileIsOnlyReplacedInTheVersionThatWasRead() {
        val headers = ArrayList<String?>()
        var code = 204
        answering({ null }, { request ->
            headers.add(request.getHeader("If-Match") ?: "none:" + request.getHeader("If-None-Match"))
            MockResponse().setResponseCode(code).setHeader("ETag", "\"new\"")
        })
        val cloud = cloud()
        assertEquals("new", cloud.putIf(file, ByteArray(1), "old"))
        assertEquals("new", cloud.putIf(file, ByteArray(1), null))
        assertEquals(listOf("\"old\"", "none:*"), headers)
        code = 412
        assertThrows(Cloud.Changed::class.java) { cloud.putIf(file, ByteArray(1), "old") }
        code = 409
        assertThrows(Cloud.NotFound::class.java) { cloud.putIf(file, ByteArray(1), "old") }
        code = 507
        assertThrows(IOException::class.java) { cloud.putIf(file, ByteArray(1), "old") }
        assertThrows(SecurityException::class.java) { cloud.putIf("Documents/a", ByteArray(1), null) }
    }

    @Test fun aFileThatIsTooLargeIsNotRead() {
        val cloud = cloud()
        assertEquals("content", String(cloud.get(file, 7)))
        assertThrows(Cloud.TooLarge::class.java) { cloud.get(file, 6) }
    }
}
