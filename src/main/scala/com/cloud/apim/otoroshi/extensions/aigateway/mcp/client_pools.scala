package com.cloud.apim.otoroshi.extensions.aigateway.mcp

import dev.langchain4j.mcp.client.McpClient
import otoroshi.env.Env
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future, Promise, blocking}
import scala.util.Try

// `settings` tells the version of the connector, `target` what its transport gives for a caller. Both are hashes: the
// token of the caller can be part of the second one
case class McpClientKey(connector: String, settings: String, target: String)

/**
 * The clients the MCP connectors keep from a call to the next one. A client is made with what the transport of its
 * connector gives for a caller (the url, the headers and the token in them, the environment of the process): the callers
 * for whom it gives the same share their clients, the others have clients of their own.
 *
 * The clients every caller shares are kept as long as their connector does not change. The ones of some callers are
 * closed when they were not used for a while, and a connector only keeps the ones of the last callers.
 */
object McpClientPools {

  val MaxCallers: Int = 20
  val MaxIdle: FiniteDuration = 5.minutes

  private enum Taken {
    case Kept(client: McpClient)
    // a client can be added to the pool
    case Room
    case Busy
    case Closed
  }

  private class Pool(val shared: Boolean) {
    private val idle = scala.collection.mutable.Queue.empty[McpClient]
    // the idle ones and the ones in use
    private var size = 0
    private var closed = false
    @volatile var usedAt: Long = System.currentTimeMillis()

    def take(max: Int): Taken = synchronized {
      usedAt = System.currentTimeMillis()
      if (closed) Taken.Closed
      else if (idle.nonEmpty) Taken.Kept(idle.dequeue())
      else if (size < max) {
        size += 1
        Taken.Room
      } else Taken.Busy
    }
    def give(client: McpClient)(using ec: ExecutionContext): Unit = synchronized {
      usedAt = System.currentTimeMillis()
      if (closed) release(client) else idle.enqueue(client)
    }
    def notMade(): Unit = synchronized(size -= 1)
    // the clients in use are closed when they are given back
    def close()(using ec: ExecutionContext): Unit = synchronized {
      closed = true
      idle.dequeueAll(_ => true).foreach(release)
    }
    def closeIfUnused(since: Long)(using ec: ExecutionContext): Boolean = synchronized {
      val unused = idle.size == size && usedAt <= since
      if (unused) close()
      unused
    }
  }

  private val pools = new TrieMap[McpClientKey, Pool]()

  // closing can wait for a process or for a server: nobody waits for it
  private def release(client: McpClient)(using ec: ExecutionContext): Unit = Future(blocking {
    Try(client.close()).failed.foreach(t => AiExtension.logger.warn(s"failed to close the mcp client '${client.key()}': ${t.getMessage}"))
  })

  // a client for a single call
  def once[T](build: => McpClient)(f: McpClient => T)(using ec: ExecutionContext): Future[T] = Future {
    val client = build
    try f(client) finally release(client)
  }

  /**
   * Runs `f` with a client of the callers `key` stands for, `max` being how many of them are used at the same time.
   * `shared` tells that `key` stands for every caller.
   */
  def use[T](key: McpClientKey, shared: Boolean, max: Int)(build: => McpClient)(f: McpClient => T)(using ec: ExecutionContext, env: Env): Future[T] = {
    def withKept(pool: Pool, client: McpClient): Future[T] =
      Future.fromTry(try Try(f(client)) finally pool.give(client))
    poolOf(key, shared) match {
      case None       => once(build)(f)
      case Some(pool) => pool.take(max) match {
        case Taken.Kept(client) => withKept(pool, client)
        case Taken.Room         => Try(build).fold(
          error => {
            pool.notMade()
            Future.failed(error)
          },
          client => withKept(pool, client)
        )
        case Taken.Busy         =>
          val promise = Promise[T]()
          env.otoroshiScheduler.scheduleOnce(100.millis)(promise.completeWith(use(key, shared, max)(build)(f)))
          promise.future
        case Taken.Closed       =>
          pools.remove(key, pool)
          use(key, shared, max)(build)(f)
      }
    }
  }

  // None when the connector keeps the clients of as many callers as it can, all of them being in use
  private def poolOf(key: McpClientKey, shared: Boolean)(using ec: ExecutionContext): Option[Pool] = pools.get(key).orElse(synchronized {
    pools.get(key).orElse {
      val others = if (shared) Seq.empty else pools.toSeq.collect { case (k, pool) if k.connector == key.connector && !pool.shared => (k, pool, pool.usedAt) }
      val room = others.size < MaxCallers || others.sortBy(_._3).exists { case (k, pool, _) =>
        val closed = pool.closeIfUnused(System.currentTimeMillis())
        if (closed) pools.remove(k, pool)
        closed
      }
      Option.when(room) {
        val pool = new Pool(shared)
        pools.put(key, pool)
        pool
      }
    }
  })

  // Closes the clients of the connectors that changed or that are not there anymore (`settingsOf` gives the settings of
  // the ones that are), and the ones of the callers who did not come back
  def sweep(maxIdle: FiniteDuration = MaxIdle)(settingsOf: String => Option[String])(using ec: ExecutionContext): Unit = {
    val since = System.currentTimeMillis() - maxIdle.toMillis
    pools.foreach { case (key, pool) =>
      val current = settingsOf(key.connector).contains(key.settings)
      if (!current) pool.close()
      if (!current || (!pool.shared && pool.closeIfUnused(since))) pools.remove(key, pool)
    }
  }
}
