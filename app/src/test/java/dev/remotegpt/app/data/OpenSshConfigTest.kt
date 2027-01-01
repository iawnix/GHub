package dev.remotegpt.app.data

import dev.remotegpt.client.*
import org.junit.Assert.*
import org.junit.Test

class OpenSshConfigTest {
    @Test fun privateKeyReadIsBoundedAndWipesItsOnlyBufferEvenOnFailure() {
        val kind = "OPENSSH PRIVATE KEY"
        val header = "-----BEGIN $kind-----\n"
        val footer = "\n-----END $kind-----\n"
        val text = header + "x".repeat(65_536 - header.length - footer.length) + footer
        for (data in listOf(text, text + " ", "invalid")) {
            val input = object : java.io.ByteArrayInputStream(data.encodeToByteArray()) {
                lateinit var buffer: ByteArray
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (::buffer.isInitialized) assertSame(buffer, bytes)
                    buffer = bytes
                    return super.read(bytes, offset, minOf(length, 257))
                }
            }
            if (data == text) assertTrue(readPrivateKey(input) == text)
            else assertThrows(IllegalArgumentException::class.java) { readPrivateKey(input) }
            assertEquals(65_537, input.buffer.size)
            assertTrue(input.buffer.all { it == 0.toByte() })
        }
    }

    @Test fun onlyDirectUnambiguousPrivateKeyNamesCanBeLinked() {
        assertEquals("example_identity", identityFileName("~/.ssh/example_identity"))
        assertEquals("test key", identityFileName("""~\.ssh\test key"""))
        for (path in listOf("/tmp/key", "../key", "~/.ssh/", "~/.ssh/../key", "~/.ssh/sub/key",
            "~/.ssh/config.example", "~/.ssh/id.pub", "~/.ssh/known_hosts", "~/.ssh/%r", "~/.ssh/authorized_keys")) {
            assertNull(path, identityFileName(path))
        }
    }

    @Test fun aliasesAndDefaultsUseOpenSshFirstMatchAndNeverLoadLocalPaths() {
        val config = OpenSshConfig.parse("""
            Host train demo # this is a comment
              HostName=compute.example
              User gpu
              Port 2223
              IdentityFile "~/.ssh/example identity#1"
              IdentitiesOnly yes
            Host * !demo
              User fallback
              Port 2022
            Host pass
              HostName private
              PreferredAuthentications password
        """.trimIndent())
        assertEquals(listOf("train", "demo", "pass"), config.entries.map { it.profile.name })
        val first = config.entries.first()
        assertEquals("gpu", first.profile.endpoint.username)
        assertEquals("compute.example", first.profile.endpoint.host)
        assertEquals(2223, first.profile.endpoint.port)
        assertEquals("~/.ssh/example identity#1", first.keys.values.single())
        assertEquals(AuthKind.PRIVATE_KEY, first.profile.endpoint.auth)
        assertEquals(2022, config.entries.last().profile.endpoint.port)
        assertEquals(AuthKind.PASSWORD, config.entries.last().profile.endpoint.auth)
        val plain = HostProfileBackup.encode(config.entries.map { it.profile }).decodeToString()
        assertFalse(plain.contains("server key"))
    }

    @Test fun jumpAliasesAndExplicitOverridesPreserveRouteAndShareOnlyExplicitlyMappedKeys() {
        val config = OpenSshConfig.parse("""
            Host train
                HostName training.example
                ProxyJump alice@gateway:10022,bob@[2001:db8::1]:2222
            Host gateway
                HostName jump.example
                Port 9922
            Host *
                User me
                IdentityFile ~/.ssh/key
        """.trimIndent())
        val train = config.entries.first()
        val jumps = train.profile.jumps
        assertEquals(listOf("jump.example", "2001:db8::1"), jumps.map { it.host })
        assertEquals(listOf("alice", "bob"), jumps.map { it.username })
        assertEquals(listOf(10022, 2222), jumps.map { it.port })
        assertEquals(3, train.keys.size)
        val mapped = mapOf("~/.ssh/key" to Credential(privateKey = "synthetic-test-value", password = "unused"))
        val plan = config.plan(setOf("train"), mapped, emptyList(), "")
        assertEquals(3, plan.secrets.size)
        assertTrue(plan.secrets.values.all { it.password.isEmpty() && it.privateKey.isNotBlank() })
        assertTrue(config.plan(setOf("train"), emptyMap(), emptyList(), "").secrets.isEmpty())
        assertTrue(config.plan(setOf("train"), mapped, listOf(train.profile.copy(defaultCwd = "/custom")), "").hosts.isEmpty())
    }

    @Test fun explicitJumpChainOverridesEachIntermediateRouteButRespectsFirstHopConfig() {
        val config = OpenSshConfig.parse("""
            Host target
                ProxyJump first,middle,relay
            Host first
                ProxyJump entry
            Host middle
                HostName middle.example
                ProxyJump first
            Host relay
                ProxyJump other
            Host *
                User member
        """.trimIndent())
        val routes = config.entries.associate { it.profile.name to it.profile.jumps.map { hop -> hop.host } }
        assertEquals(listOf("entry", "first", "middle.example", "relay"), routes["target"])
        assertEquals(listOf("entry", "first"), routes["middle"])
        assertEquals(listOf("other"), routes["relay"])
    }

    @Test fun proxyDirectivesShareFirstMatchAcrossBlocksAndWithinOneBlock() {
        val config = OpenSshConfig.parse("""
            Host direct
                ProxyCommand NoNe
            Host inherited
            Host first-jump
                ProxyJump gateway
                ProxyCommand unsupported %h
            Host first-none
                ProxyCommand none
                ProxyJump gateway
            Host blocked
                ProxyCommand unsupported %h
                ProxyJump none
            Host gateway
                ProxyJump none
            Host * !gateway
                ProxyJump gateway
            Host *
                ProxyCommand unsupported %h
        """.trimIndent())
        val routes = config.entries.associate { entry ->
            entry.profile.name to entry.profile.jumps.map { it.host }
        }
        assertEquals(setOf("direct", "inherited", "first-jump", "first-none", "gateway"), routes.keys)
        assertEquals(1, config.skipped)
        assertEquals(listOf("gateway"), routes["first-jump"])
        assertEquals(listOf("gateway"), routes["inherited"])
        for (name in listOf("direct", "first-none", "gateway")) assertTrue(routes.getValue(name).isEmpty())
    }

    @Test fun onlyASingleProxyCommandNoneTokenCanDisableAProxy() {
        val config = OpenSshConfig.parse("""
            Host commented
                ProxyCommand none # use a direct connection
            Host quoted
                ProxyCommand="NoNe" # comment
            Host single
                ProxyCommand 'none'
            Host extra
                ProxyCommand none extra
            Host extra-empty
                ProxyCommand none ""
            Host literal
                ProxyCommand "none # not a comment"
            Host malformed
                ProxyCommand "none
            Host gateway
                ProxyJump none
            Host *
                ProxyJump gateway
        """.trimIndent())
        assertEquals(listOf("commented", "quoted", "single", "gateway"), config.entries.map { it.profile.name })
        assertTrue(config.entries.all { it.profile.jumps.isEmpty() })
        assertEquals(4, config.skipped)
    }

    @Test fun malformedIdentitiesCannotTurnAnAliasOrItsJumpIntoAPasswordConnection() {
        val config = OpenSshConfig.parse("""
            Host invalid
                IdentityFile ~/.ssh/example one
                IdentityFile ~/.ssh/ignored
            Host dependent
                ProxyJump invalid
            Host missing
                IdentityFile # missing argument
            Host blank
                IdentityFile "   "
            Host extra
                IdentityFile "" ~/.ssh/example
            Host malformed
                IdentityFile "~/.ssh/example
            Host quoted
                IdentityFile "~/.ssh/example # one" # comment
            Host escaped
                IdentityFile ~/.ssh/example\ two
            Host disabled
                IdentityFile "none" # intentional
            Host ordinary
            Host *
                User demo
        """.trimIndent())
        val entries = config.entries.associateBy { it.profile.name }
        assertEquals(setOf("quoted", "escaped", "disabled", "ordinary"), entries.keys)
        assertEquals(6, config.skipped)
        assertEquals("~/.ssh/example # one", entries.getValue("quoted").keys.values.single())
        assertEquals("~/.ssh/example two", entries.getValue("escaped").keys.values.single())
        val plan = config.plan(entries.keys, emptyMap(), emptyList(), "")
        assertTrue(plan.secrets.isEmpty())
        assertEquals(listOf(AuthKind.PRIVATE_KEY, AuthKind.PRIVATE_KEY, AuthKind.PASSWORD, AuthKind.PASSWORD),
            plan.hosts.map { it.endpoint.auth })
    }

    @Test fun firstWildcardProxyAlsoAppliesToJumpsAndCannotBeOverriddenByLaterAliases() {
        val config = OpenSshConfig.parse("""
            Host * !blocked !nested
                ProxyCommand none
            Host blocked
                ProxyCommand unsupported %h
            Host nested
                ProxyJump blocked
            Host blocked
                ProxyJump none
            Host direct
                ProxyJump blocked
        """.trimIndent())
        assertEquals("direct", config.entries.single().profile.name)
        assertTrue(config.entries.single().profile.jumps.isEmpty())
        assertEquals(2, config.skipped)
    }

    @Test fun remoteUserInIdentityHintsTracksFinalUserOnEachHopAndWhenEdited() {
        val config = OpenSshConfig.parse("""
            Host target
                HostName target.example
                ProxyJump fixed@gateway:2222,relay
            Host gateway
                User overridden
            Host *
                IdentityFile ~/.ssh/%r-%n-%h-%p
        """.trimIndent())
        assertFalse(config.partial)
        val target = config.entries.first()
        val fixed = "~/.ssh/fixed-gateway-gateway-2222"
        assertEquals(listOf(fixed), target.keys.values.toList())
        assertEquals(target.keys, target.keysFor("  "))
        val initial = target.keysFor(" first ")
        assertEquals(listOf(fixed, "~/.ssh/first-relay-relay-22", "~/.ssh/first-target-target.example-22"),
            target.endpoints.map { initial[it.credentialId] })
        val edited = target.keysFor("second")
        val expected = listOf(fixed, "~/.ssh/second-relay-relay-22", "~/.ssh/second-target-target.example-22")
        assertEquals(expected, target.endpoints.map { edited[it.credentialId] })
        assertEquals(listOf(fixed), target.keysFor("").values.toList())

        val requested = mutableListOf<String>()
        val emptyMappings = object : Map<String, Credential> by emptyMap() {
            override fun get(key: String): Credential? { requested += key; return null }
        }
        val plan = config.plan(setOf("target"), emptyMappings, emptyList(), " second ")
        val saved = plan.hosts.single()
        assertEquals(listOf("fixed", "second", "second"), (saved.jumps + saved.endpoint).map { it.username })
        assertEquals(expected, requested)
        assertTrue(plan.secrets.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            config.plan(setOf("target"), emptyMap(), emptyList(), " ")
        }
    }

    @Test fun remoteUserCannotIntroduceAnUnexpectedFolderMatch() {
        val entry = OpenSshConfig.parse("Host target\nIdentityFile %r").entries.single()
        for (value in listOf("", "~/.ssh/unexpected", """~\.ssh\unexpected""", "%r", "a\nb")) {
            assertTrue(value, entry.keysFor(value).values.none { identityFileName(it) != null })
        }
        val names = OpenSshConfig.parse("Host target\nIdentityFile ~/.ssh/%r").entries.single()
        for (value in listOf("", "config", "known_hosts", "id.pub", "../other", "a/b", "a\\b", "%r")) {
            assertTrue(value, names.keysFor(value).values.none { identityFileName(it) != null })
        }
    }

    @Test fun substitutionsCannotCreateAnImplicitSshDirectoryOrEnableOtherTokens() {
        val config = OpenSshConfig.parse("""
            Host directory
                IdentityFile ~/%r/example
            Host address
                HostName .ssh
                IdentityFile ~/%h/example
            Host unsupported
                IdentityFile ~/.ssh/%u-%r
        """.trimIndent())
        for (entry in config.entries) {
            assertTrue(entry.profile.name, entry.keysFor(".ssh").values.none { identityFileName(it) != null })
        }
        assertTrue(config.partial)
    }

    @Test fun unsupportedCommandsAndCyclesCannotBecomeDirectConnections() {
        val config = OpenSshConfig.parse("""
            Include other.conf
            Host unsafe
                ProxyCommand command %h
            Host a
                ProxyJump b
            Host b
                ProxyJump a
            Host invalid
                Port 65536
            Host safe
                User alice
                HostName %h.example.org
                RemoteCommand command
            Match exec "never-run"
                User ignored
        """.trimIndent())
        assertEquals("safe.example.org", config.entries.single().profile.endpoint.host)
        assertEquals("alice", config.entries.single().profile.endpoint.username)
        assertEquals(4, config.skipped)
        assertTrue(config.partial)
    }

    @Test fun usernameFallbackAndMultipleIdentityFilesRequireReview() {
        val config = OpenSshConfig.parse("""
            Host prod
                IdentityFile ~/.ssh/one
                IdentityFile ~/.ssh/two
                ProxyJump gateway
            Host gateway
                User hop
                IdentityFile none
        """.trimIndent())
        assertTrue(config.partial)
        val plan = config.plan(setOf("prod"), emptyMap(), emptyList(), "gpu")
        val profile = plan.hosts.single()
        assertEquals("gpu", profile.endpoint.username)
        assertEquals("hop", profile.jumps.single().username)
        assertEquals("~/.ssh/one", config.entries.first().keys.values.single())
    }

    @Test fun oversizedExpansionsNeverProducePartialIdentityPaths() {
        val config = OpenSshConfig.parse("""
            Host target
                HostName ${"x".repeat(255)}
                IdentityFile ~/.ssh/${"%h".repeat(100)}
            Host missing
                IdentityFile ~/.ssh/${"%r".repeat(100)}
        """.trimIndent())
        assertTrue(config.partial)
        assertTrue(config.entries.first().keys.isEmpty())
        val entry = config.entries.last()
        assertTrue(entry.keysFor("x".repeat(255)).isEmpty())
        assertEquals("~/.ssh/" + "x".repeat(100), entry.keysFor("x").values.single())
    }

    @Test fun sharedKeysAreCountedOnceForEachStoredCopy() {
        val config = OpenSshConfig.parse((1..129).joinToString("\n") { "Host demo$it" } +
            "\nHost *\nUser demo\nIdentityFile ~/.ssh/example")
        val names = config.entries.map { it.profile.name }
        val linked = mapOf("~/.ssh/example" to Credential(privateKey = "x".repeat(65_536)))
        assertTrue(config.fitsCredentialBudget(names.take(1).toSet(), linked, ""))
        assertFalse(config.fitsCredentialBudget(names.toSet(), linked, ""))
        assertThrows(IllegalArgumentException::class.java) { config.plan(names.toSet(), linked, emptyList(), "") }
    }

    @Test fun unknownAliasesAndOversizedUtf8AreRejected() {
        val config = OpenSshConfig.parse("Host valid\nUser demo")
        assertThrows(IllegalArgumentException::class.java) {
            config.plan(setOf("other"), emptyMap(), emptyList(), "")
        }
        val unicode = "Host valid\n# " + "测试".repeat(100_000)
        assertThrows(IllegalArgumentException::class.java) { OpenSshConfig.parse(unicode) }
    }

    @Test fun invalidFilesDoNotProduceAliases() {
        assertThrows(IllegalArgumentException::class.java) { OpenSshConfig.parse("Host test\nPort 0") }
        assertThrows(IllegalArgumentException::class.java) { OpenSshConfig.parse("Host *\nUser x") }
        assertThrows(IllegalArgumentException::class.java) { OpenSshConfig.parse("Host test\u0000") }
    }
}
