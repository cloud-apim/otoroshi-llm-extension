package com.cloud.apim.otoroshi.extensions.aigateway.providers

import com.cloud.apim.otoroshi.extensions.aigateway.entities.{AiProvider, DecisionModel, EmbeddingModel, ModerationModel, ProviderHealthcheck}
import com.cloud.apim.otoroshi.extensions.aigateway.{ChatClient, ChatMessage, ChatPrompt, DecisionModelClient, DecisionModelClientInputOptions, EmbeddingClientInputOptions, EmbeddingModelClient, ModerationModelClient, ModerationModelClientInputOptions}
import org.apache.pekko.actor.Cancellable
import otoroshi.env.Env
import otoroshi.utils.TypedMap
import otoroshi.utils.syntax.implicits.*
import otoroshi_plugins.com.cloud.apim.extensions.aigateway.AiExtension
import play.api.libs.json.{JsValue, Json}

import java.util.concurrent.atomic.AtomicReference
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/**
 * Finding out that an account has no credit left when the first user call fails is finding out too late: every
 * call fails until someone tops it up. A cheap inference call, run on a slow schedule, sees it coming.
 *
 * The probe deliberately makes a real - if minimal - inference call rather than listing models: a models
 * listing answers 200 on an account at zero, so it would report a healthy provider right up to the outage.
 *
 * The probe does not interpret anything: it goes through the same provider api as user traffic, so the quota
 * observation already wired there records the outcome and raises the alerts.
 */
object ProviderHealthchecks {

  private val schedulerRef = new AtomicReference[Cancellable]()
  private val lastRunAt = new TrieMap[String, Long]()

  // how often the scheduler looks for providers due to be probed, not how often a provider is probed
  private val tick = 30.seconds

  def start(env: Env, ext: AiExtension): Unit = {
    given ec: ExecutionContext = env.otoroshiExecutionContext
    schedulerRef.set(env.otoroshiScheduler.scheduleAtFixedRate(tick, tick) { () =>
      scala.util.Try(runDue(env, ext)).recover {
        case err => AiExtension.logger.error("error while running provider healthchecks", err)
      }
      ()
    })
  }

  def stop(): Unit = {
    Option(schedulerRef.get()).foreach(_.cancel())
    lastRunAt.clear()
  }

  /**
   * The models probed on a schedule, with their settings and their probe: text providers, and the embedding,
   * moderation and decision models, whose probe costs next to nothing (a word to embed or to moderate, a yes / no
   * question). A decision answered by a text provider is left to the health check of that provider.
   */
  private def probed(ext: AiExtension)(using ec: ExecutionContext, env: Env): Seq[(String, ProviderHealthcheck, () => Future[Unit])] = {
    ext.states.allProviders().filter(_.healthcheck.enabled).map(p => (p.id, p.healthcheck, () => probe(p))) ++
      ext.states.allEmbeddingModels().filter(_.healthcheckSettings.enabled).map(m => (m.id, m.healthcheckSettings, () => probe(m))) ++
      ext.states.allModerationModels().filter(_.healthcheckSettings.enabled).map(m => (m.id, m.healthcheckSettings, () => probe(m))) ++
      ext.states.allDecisionModels().filter(m => m.healthcheckSettings.enabled && !m.isEmulated).map(m => (m.id, m.healthcheckSettings, () => probe(m)))
  }

  def runDue(env: Env, ext: AiExtension): Unit = {
    given ev: Env = env
    given ec: ExecutionContext = env.otoroshiExecutionContext
    val now = System.currentTimeMillis()
    probed(ext).foreach { case (id, settings, run) =>
      val due = lastRunAt.get(id).forall(last => (now - last) >= settings.everyMs)
      if (due) {
        lastRunAt.update(id, now)
        run()
      }
    }
  }

  /** one minimal inference call, one per target for a provider with targets: their quotas are per endpoint. The
    * result is ignored on purpose: what matters is the http status, which the provider api records into the quota
    * state on its way back. */
  def probe(provider: AiProvider)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val settings = provider.healthcheck
    val body = Json.obj("max_tokens" -> settings.maxTokens, "max_completion_tokens" -> settings.maxTokens)
    val prompt = ChatPrompt(Seq(ChatMessage.input("user", settings.prompt, None, Json.obj())))
    probeServers[ChatClient](s"provider '${provider.name}'", provider.withModel(settings.model).getRawChatClient(), {
      case targets: TargetsChatClient => Some(targets.targetClients)
      case _ => None
    })(_.call(prompt, TypedMap.empty, body))
  }

  /** the embedding of one word, one per target */
  def probe(model: EmbeddingModel)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val settings = model.healthcheckSettings
    probeServers[EmbeddingModelClient](s"embedding model '${model.name}'", model.withModel(settings.model).getRawEmbeddingModelClient(), {
      case targets: TargetsEmbeddingModelClient => Some(targets.pool.targetClients)
      case _ => None
    })(_.embed(EmbeddingClientInputOptions(Seq(settings.prompt)), Json.obj("input" -> settings.prompt), TypedMap.empty))
  }

  /** the moderation of one word, one per target */
  def probe(model: ModerationModel)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val settings = model.healthcheckSettings
    probeServers[ModerationModelClient](s"moderation model '${model.name}'", model.withModel(settings.model).getRawModerationModelClient(), {
      case targets: TargetsModerationModelClient => Some(targets.pool.targetClients)
      case _ => None
    })(_.moderate(ModerationModelClientInputOptions.text(settings.prompt), Json.obj("input" -> settings.prompt), TypedMap.empty))
  }

  /** a yes / no question on a state of one word, one per target */
  def probe(model: DecisionModel)(using ec: ExecutionContext, env: Env): Future[Unit] = {
    val settings = model.healthcheckSettings
    val body = Json.obj(
      "state" -> settings.prompt,
      "questions" -> Json.obj("healthcheck" -> Json.obj("type" -> "noul", "instructions" -> "Is this a health check?")),
    )
    DecisionModelClientInputOptions.format.reads(body).asOpt match {
      case None => ().vfuture
      case Some(opts) =>
        probeServers[DecisionModelClient](s"decision model '${model.name}'", model.withModel(settings.model).getRawDecisionModelClient(), {
          case targets: TargetsDecisionModelClient => Some(targets.pool.targetClients)
          case _ => None
        })(_.decide(opts, body, TypedMap.empty))
    }
  }

  // one probe per server: each target of a model with targets, the model otherwise
  private def probeServers[C](name: String, client: Option[C], targetsOf: C => Option[Seq[(ProviderTarget, C)]])(call: C => Future[Either[JsValue, ?]])(using ec: ExecutionContext, env: Env): Future[Unit] = {
    client match {
      case None =>
        AiExtension.logger.warn(s"unable to build a client to probe ${name}")
        ().vfuture
      case Some(c) => targetsOf(c) match {
        case Some(targets) => Future.sequence(targets.map { case (target, tc) => probeWith(s"${name} (target '${target.id}')")(call(tc)) }).map(_ => ())
        case None => probeWith(name)(call(c))
      }
    }
  }

  private def probeWith(name: String)(call: => Future[Either[JsValue, ?]])(using ec: ExecutionContext, env: Env): Future[Unit] = {
    Try(call).fold(Future.failed, identity).map {
      case Left(err) => AiExtension.logger.debug(s"healthcheck probe for ${name} failed: ${err}")
      case Right(_) => AiExtension.logger.debug(s"healthcheck probe for ${name} succeeded")
    }.recover {
      case err => AiExtension.logger.debug(s"healthcheck probe for ${name} threw: ${err.getMessage}")
    }
  }
}
