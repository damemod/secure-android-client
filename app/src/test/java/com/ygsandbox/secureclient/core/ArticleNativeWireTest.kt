package com.ygsandbox.secureclient.core

import com.ygsandbox.secureclient.domain.model.ArticleBlockKind
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ArticleNativeWireTest {
    @get:Rule val folder = TemporaryFolder()

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        namingStrategy = JsonNamingStrategy.SnakeCase
        explicitNulls = false
        encodeDefaults = true
    }

    @Test fun nativeFeedHomeAndHtmlDetailUseTheSameDeclaredSource() {
        val fixtureRoot = System.getenv("P5_ARTICLE_FIXTURE_ROOT")
        assumeTrue(!fixtureRoot.isNullOrBlank())
        val examples = File(requireNotNull(fixtureRoot))
        val source = NativeBridge.importPluginDecoded(examples.resolve("plugins/article-feed.json").readText())
            .copy(installationId = UUID.randomUUID().toString())
        NativeBridge.storageSavePlugins(folder.root.path, listOf(source))
        val reloaded = NativeBridge.storageLoadPlugins(folder.root.path).single()
        assertEquals("/story/", reloaded.manifest.site?.feedCatalogV1?.pathPrefix)
        assertEquals(source, reloaded)
        val encoded = json.encodeToString(reloaded.manifest)
        val home = NativeBridge.parseHomeDecoded(examples.resolve("fixtures/article/catalog.rss.xml").readText(), encoded)
        assertEquals(listOf("entry-1", "entry-2"), home.cards.map { it.id })
        val detail = NativeBridge.parseDetailDecoded(examples.resolve("fixtures/article/detail.html").readText(), encoded)
        assertEquals(4, detail.articleBlocks?.size)
    }

    @Test fun nativeArticleRouteSurvivesStorageAndDeliversOnlyPlainBlocks() {
        val fixtureRoot = System.getenv("P5_ARTICLE_FIXTURE_ROOT")
        assumeTrue(!fixtureRoot.isNullOrBlank())
        val examples = File(requireNotNull(fixtureRoot))
        for (family in listOf("html", "json")) {
            val raw = examples.resolve("plugins/article-$family.json").readText()
            val imported = NativeBridge.importPluginDecoded(raw).copy(installationId = UUID.randomUUID().toString())
            assertFalse(imported.enabled)
            assertFalse(imported.domainConfirmed)
            assertNotNull(imported.manifest.site?.articleBodyV1)
            NativeBridge.storageSavePlugins(folder.root.path, listOf(imported))
            val reloaded = NativeBridge.storageLoadPlugins(folder.root.path).single()
            assertEquals(imported, reloaded)
            val encoded = json.encodeToString(reloaded.manifest)
            val listing = examples.resolve("fixtures/article/listing.$family").readText()
            assertEquals("entry-1", NativeBridge.parseListingDecoded(listing, encoded).single().id)
            val response = examples.resolve("fixtures/article/detail.$family").readText()
            val parsed = NativeBridge.parseDetailDecoded(response, encoded)
            assertEquals("A field note", parsed.title)
            assertEquals("", parsed.id)
            assertTrue(parsed.sources.isEmpty())
            val blocks = requireNotNull(parsed.articleBlocks)
            assertEquals(listOf(ArticleBlockKind.Heading, ArticleBlockKind.Paragraph,
                ArticleBlockKind.Quote, ArticleBlockKind.ListItem), blocks.map { it.kind })
            assertEquals("We saw a rare visitor.", blocks[1].text)
            val invalid = if (family == "html") "<h1>Title</h1>" else """{"article":{"title":"Title","blocks":[]}}"""
            assertTrue(runCatching { NativeBridge.parseDetailDecoded(invalid, encoded) }.isFailure)
        }
    }
}
