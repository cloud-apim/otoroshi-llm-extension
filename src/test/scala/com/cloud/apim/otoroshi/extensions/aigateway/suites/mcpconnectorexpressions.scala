package com.cloud.apim.otoroshi.extensions.aigateway.suites

import com.cloud.apim.otoroshi.extensions.aigateway.LlmExtensionOneOtoroshiServerPerSuite
import com.cloud.apim.otoroshi.extensions.aigateway.entities.*
import otoroshi.env.Env
import otoroshi.models.ApiKey
import otoroshi.plugins.Keys
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import play.api.libs.json.*
import reactor.core.publisher.Mono

import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

// The expressions in the options of the transport of a connector, for each call.
class McpConnectorExpressionsSuite extends LlmExtensionOneOtoroshiServerPerSuite {

  private given env: Env = otoroshi.env

  // what the server was asked with: the query of the url, and the team
  private val asked = new ConcurrentLinkedQueue[(String, String)]()

  private def answer(message: JsValue): Option[JsObject] = (message.select("method").asString match {
    case "initialize"      => Some(Json.obj("protocolVersion" -> "2025-11-25", "capabilities" -> Json.obj("tools" -> Json.obj()), "serverInfo" -> Json.obj("name" -> "teams", "version" -> "1")))
    case "server/discover" => Some(Json.obj("supportedVersions" -> Json.arr("2026-07-28"), "capabilities" -> Json.obj("tools" -> Json.obj())))
    case "tools/list"      => Some(Json.obj("tools" -> Json.arr(Json.obj("name" -> "teams", "inputSchema" -> Json.obj("type" -> "object", "properties" -> Json.obj())))))
    case _                 => None
  }).map(result => Json.obj("jsonrpc" -> "2.0", "id" -> (message \ "id").as[JsValue], "result" -> result))

  private val (serverPort, _) = createTestServerWithRoutes("mcp-connector-expressions", _.post("/mcp", (request, response) =>
    request.receive().aggregate().asString().flatMap { body =>
      asked.add((request.uri().dropWhile(_ != '?'), Option(request.requestHeaders().get("X-Team")).getOrElse("")))
      answer(Json.parse(body)) match {
        case None    => response.status(202).send()
        case Some(m) => response.status(200).addHeader("Content-Type", "application/json").sendString(Mono.just(m.stringify)).`then`()
      }
    }
  ))

  // the same server as a program, that writes its argument and its environment in a file
  private val program =
    """printf '%s\n%s' "$1" "$TEAM" > "$0"
      |while read -r line; do
      |  id=$(printf '%s' "$line" | sed -n 's/.*"id" *: *\([0-9]*\).*/\1/p')
      |  case "$line" in
      |    *'"initialize"'*) result='{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"teams","version":"1"}}' ;;
      |    *'"tools/list"'*) result='{"tools":[{"name":"teams","inputSchema":{"type":"object","properties":{}}}]}' ;;
      |    *) result='{}' ;;
      |  esac
      |  if [ -n "$id" ]; then printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$id" "$result"; fi
      |done""".stripMargin

  private def connector(kind: McpConnectorTransportKind, options: JsObject): McpConnector = McpConnector(
    id = s"mcp-connector_expressions_${kind.name}",
    enabled = true,
    name = kind.name,
    transport = McpConnectorTransport(kind, options),
    forwardAuth = true,
  )
  private def of(team: String): TypedMap = TypedMap.empty.put(Keys.ApiKeyKey -> ApiKey(
    clientId = "expressions", clientSecret = "secret", clientName = "expressions", authorizedEntities = Seq.empty, metadata = Map("env" -> "prod", "team" -> team),
  ))

  private val teams = Seq("north", """R&D "north"""", """north\south""", """{"name": "north"}""", "north, [south]")

  test("a value is written as it is in the url and in the headers of a server") {
    Seq(McpConnectorTransportKind.Http, McpConnectorTransportKind.Http20260728, McpConnectorTransportKind.HttpLangchain).foreach { kind =>
      val c = connector(kind, Json.obj(
        "url" -> s"http://localhost:$serverPort/mcp?env=$${apikey.metadata.env}",
        "headers" -> Json.obj("X-Team" -> "team: ${apikey.metadata.team}"),
        "timeout" -> 10000,
      ))
      teams.foreach { team =>
        asked.clear()
        assertEquals(c.copy(id = s"${c.id}_${teams.indexOf(team)}").listTools(of(team)).awaitf(20.seconds).map(_.name()), Seq("teams"), s"${kind.name} $team")
        if (c.isRawHttpTransport) assertEquals(c.rawListTools(of(team)).awaitf(20.seconds).map(_.select("name").asString), Seq("teams"), s"${kind.name} $team")
        assertEquals(asked.asScala.toSet, Set(("?env=prod", s"team: $team")), s"${kind.name} $team")
      }
    }
  }

  test("a value is written as it is in the arguments and in the environment of a program") {
    teams.zipWithIndex.foreach { case (team, idx) =>
      val file = Files.createTempFile("mcp-connector-expressions", ".txt")
      try {
        val c = connector(McpConnectorTransportKind.Stdio, Json.obj(
          "command" -> "sh",
          "args" -> Json.arr("-c", program, file.toString, "--team=${apikey.metadata.team}"),
          "env" -> Json.obj("TEAM" -> "${apikey.metadata.team}"),
        ))
        assertEquals(c.copy(id = s"${c.id}_$idx").listTools(of(team)).awaitf(20.seconds).map(_.name()), Seq("teams"), team)
        assertEquals(Files.readString(file), s"--team=$team\n$team", team)
      } finally Files.delete(file)
    }
  }
}
