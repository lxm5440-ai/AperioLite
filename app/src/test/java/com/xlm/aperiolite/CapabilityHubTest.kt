package com.xlm.aperiolite

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.xlm.aperiolite.core.CapabilityAvailability
import com.xlm.aperiolite.core.CapabilityAvailabilityState
import com.xlm.aperiolite.core.CapabilityCost
import com.xlm.aperiolite.core.CapabilityDescriptor
import com.xlm.aperiolite.core.CapabilityDomain
import com.xlm.aperiolite.core.CapabilityHub
import com.xlm.aperiolite.core.CapabilityProvider
import com.xlm.aperiolite.core.CapabilityQuery
import com.xlm.aperiolite.core.CapabilitySource
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.syncFromPluginRegistry
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CapabilityHubTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        CapabilityHub.clearForTests()
        PluginRegistry.clearAll()
    }

    @After
    fun tearDown() {
        CapabilityHub.clearForTests()
        PluginRegistry.clearAll()
    }

    @Test
    fun networkProvidersRequireExplicitNetworkPermission() {
        val provider = provider(
            id = "test.web",
            domain = CapabilityDomain.WEB_SEARCH,
            source = CapabilitySource.FREE_NETWORK,
            cost = CapabilityCost.FREE,
            localOnly = false
        )
        assertTrue(CapabilityHub.register(provider))

        val blocked = CapabilityHub.resolve(
            context,
            CapabilityQuery(CapabilityDomain.WEB_SEARCH)
        )
        val allowed = CapabilityHub.resolve(
            context,
            CapabilityQuery(
                domain = CapabilityDomain.WEB_SEARCH,
                allowNetwork = true
            )
        )

        assertTrue(blocked.isEmpty())
        assertEquals(listOf("test.web"), allowed.map { it.descriptor.id })
    }

    @Test
    fun unknownCostIsNeverAutomaticallySelected() {
        assertTrue(CapabilityHub.register(provider(
            id = "test.unknown",
            domain = CapabilityDomain.CONNECTORS,
            source = CapabilitySource.USER_CONFIGURED,
            cost = CapabilityCost.UNKNOWN,
            localOnly = false
        )))

        val candidates = CapabilityHub.resolve(
            context,
            CapabilityQuery(
                domain = CapabilityDomain.CONNECTORS,
                allowNetwork = true,
                allowMetered = true,
                allowPaid = true
            )
        )
        assertTrue(candidates.isEmpty())
        val routing = CapabilityHub.routeTools(emptyList(), "查询 GitHub 仓库")
        assertTrue(routing.preferredNames.isEmpty())
    }

    @Test
    fun registryBridgeTracksDisableAndRemoval() {
        val tool = FakeTool()
        val searchTool = object : FakeTool() {
            override val name = "网页搜索工具"
            override val nameEn = "web_search"
            override val description = "通过网页搜索公开信息"
        }
        val plugin = object : Plugin {
            override val name = "能力中心测试插件"
            override fun tools(): List<Tool> = listOf(tool, searchTool)
        }
        val manifest = PluginManifest(
            id = "capability_test",
            name = "能力中心测试插件",
            version = "1.0.0",
            apiVersion = 1,
            minHostVersionCode = 1
        )
        assertTrue(PluginRegistry.register(manifest, plugin, 1).ok)
        PluginRegistry.setEnabled(manifest.id, true)
        CapabilityHub.syncFromPluginRegistry()

        fun registeredProvider() = CapabilityHub.inspect(context).firstOrNull {
            manifest.id in it.descriptor.tags
        }
        assertTrue(registeredProvider()?.availability?.state ==
            CapabilityAvailabilityState.READY)
        val registeredDomains = CapabilityHub.inspect(context)
            .filter { manifest.id in it.descriptor.tags }
            .map { it.descriptor.domain }.toSet()
        assertTrue(CapabilityDomain.PERSONAL_PRODUCTIVITY in registeredDomains)
        assertTrue(CapabilityDomain.WEB_SEARCH in registeredDomains)

        PluginRegistry.setEnabled(manifest.id, false)
        assertTrue(registeredProvider()?.availability?.state ==
            CapabilityAvailabilityState.UNAVAILABLE)
        assertFalse(registeredProvider()?.descriptor?.enabled ?: true)

        PluginRegistry.setEnabled(manifest.id, true)
        assertTrue(PluginRegistry.unregister(manifest.id).ok)
        assertTrue(registeredProvider()?.availability?.state ==
            CapabilityAvailabilityState.UNAVAILABLE)
        assertFalse(registeredProvider()?.descriptor?.enabled ?: true)
        assertFalse(CapabilityHub.resolve(
            context,
            CapabilityQuery(CapabilityDomain.PERSONAL_PRODUCTIVITY)
        ).any { manifest.id in it.descriptor.tags })
    }

    @Test
    fun requestIntentPromotesMatchingFreeCapabilityTools() {
        val capabilityTool = object : FakeTool() {
            override val name = "计算器"
            override val nameEn = "calculator"
            override val description = "本地计算工具，计算数学表达式"
        }
        val otherTool = object : FakeTool() {
            override val name = "普通工具"
            override val nameEn = "ordinary_tool"
        }
        assertTrue(CapabilityHub.register(object : CapabilityProvider {
            override val descriptor = CapabilityDescriptor(
                id = "test.compute",
                title = "本地计算",
                domain = CapabilityDomain.COMPUTE,
                source = CapabilitySource.ON_DEVICE,
                cost = CapabilityCost.FREE,
                localOnly = true
            )
            override fun availability(context: Context) =
                CapabilityAvailability(CapabilityAvailabilityState.READY)
            override fun tools(): List<Tool> = listOf(capabilityTool)
        }))

        val ordered = CapabilityHub.prioritizeTools(
            listOf(otherTool), "帮我计算 12 乘 8"
        )
        assertEquals("calculator", ordered.first().nameEn)
        assertTrue(ordered.any { it.nameEn == "ordinary_tool" })
        val shortlist = com.xlm.aperiolite.core.ModelShortlist.pick(
            "帮我计算 12 乘 8", listOf(otherTool), pickLimit = 6
        )
        assertTrue(shortlist.tools.any { it.nameEn == "calculator" })
    }

    private fun provider(
        id: String,
        domain: CapabilityDomain,
        source: CapabilitySource,
        cost: CapabilityCost,
        localOnly: Boolean
    ) = object : CapabilityProvider {
        override val descriptor = CapabilityDescriptor(
            id = id,
            title = id,
            domain = domain,
            source = source,
            cost = cost,
            localOnly = localOnly
        )
        override fun availability(context: Context) =
            CapabilityAvailability(CapabilityAvailabilityState.READY)
        override fun tools(): List<Tool> = listOf(FakeTool())
    }

    private open class FakeTool : Tool {
        override val name = "能力中心测试工具"
        override val nameEn = "capability_test_tool"
        override val description = "能力中心单元测试"
        override val paramsSchema = "{\"type\":\"object\",\"properties\":{}}"
        override val risk = Risk.SAFE
        override fun match(text: String) = false
        override fun describe(text: String) = name
        override fun run(ctx: Context, text: String) =
            ToolResult(true, "ok")
    }
}
