package com.cloud.apim.otoroshi.extensions.aigateway.suites

import otoroshi_plugins.com.cloud.apim.otoroshi.extensions.aigateway.plugins.McpToolsQuotaConfig

// The quotas of an api key of its own: the windows its `mcp_tools_quota` metadata names replace the ones of the plugin.
class McpToolsQuotaSuite extends munit.FunSuite {

  private val plugin = McpToolsQuotaConfig(perMinute = 10L, perDay = 100L, perMonth = 0L)

  test("the windows of a key are read, whatever separates them; what is not one is ignored") {
    assertEquals(McpToolsQuotaConfig.windowsOf("per_minute=5,per_day=50 per_month=500"), Map("per_minute" -> 5L, "per_day" -> 50L, "per_month" -> 500L))
    assertEquals(McpToolsQuotaConfig.windowsOf(" PER_DAY = 0 "), Map.empty[String, Long])
    assertEquals(McpToolsQuotaConfig.windowsOf("PER_DAY=0"), Map("per_day" -> 0L))
    assertEquals(McpToolsQuotaConfig.windowsOf("per_day=-1,per_week=3,per_month=abc,per_minute"), Map.empty[String, Long])
    assertEquals(McpToolsQuotaConfig.windowsOf(""), Map.empty[String, Long])
  }

  test("a key without quotas of its own counts against the ones of the plugin") {
    assertEquals(McpToolsQuotaConfig.forKey(plugin, Map.empty), plugin)
    assertEquals(McpToolsQuotaConfig.forKey(plugin, Map("other" -> "per_day=1")), plugin)
  }

  test("the windows a key names replace those of the plugin, the others stay; 0 lifts a limit") {
    assertEquals(McpToolsQuotaConfig.forKey(plugin, Map("mcp_tools_quota" -> "per_day=1000")), plugin.copy(perDay = 1000L))
    assertEquals(McpToolsQuotaConfig.forKey(plugin, Map("mcp_tools_quota" -> "per_minute=0,per_month=20")), plugin.copy(perMinute = 0L, perMonth = 20L))
    // every window lifted: no quota for this key
    assert(McpToolsQuotaConfig.forKey(plugin, Map("mcp_tools_quota" -> "per_minute=0,per_day=0")).isEmpty)
    // a plugin without quotas, a key with some: they count
    assert(!McpToolsQuotaConfig.forKey(McpToolsQuotaConfig.default, Map("mcp_tools_quota" -> "per_day=3")).isEmpty)
  }
}
