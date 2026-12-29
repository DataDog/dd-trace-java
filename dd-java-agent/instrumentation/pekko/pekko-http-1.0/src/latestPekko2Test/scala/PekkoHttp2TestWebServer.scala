import datadog.trace.agent.test.base.HttpServer
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.Http.ServerBinding
import org.apache.pekko.http.scaladsl.model.HttpMethods.GET
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server._
import org.apache.pekko.stream.Materializer

import java.net.URI
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.language.postfixOps

class PekkoHttp2TestWebServer(binder: PekkoHttp2TestWebServer.Binder) extends HttpServer {
  implicit val system: ActorSystem        = ActorSystem(binder.name)
  implicit val materializer: Materializer = Materializer(system)
  private var port: Int                   = 0
  private var binding: ServerBinding      = _

  override def start(): Unit = {
    binding = Await.result(binder.bind(0), 10 seconds)
    port = binding.localAddress.getPort
  }

  override def stop(): Unit = {
    val activeBinding = binding
    binding = null
    var unbindError: Throwable = null
    try {
      if (activeBinding != null) {
        Await.result(activeBinding.unbind(), 10 seconds)
      }
    } catch {
      case t: Throwable =>
        unbindError = t
        throw t
    } finally {
      try {
        Await.result(system.terminate(), 10 seconds)
      } catch {
        case terminateError: Throwable =>
          if (unbindError != null) {
            unbindError.addSuppressed(terminateError)
          } else {
            throw terminateError
          }
      }
    }
  }

  override def address(): URI = new URI("http://localhost:" + port + "/")
}

object PekkoHttp2TestWebServer {

  trait Binder {
    def name: String
    def bind(port: Int)(implicit
        system: ActorSystem,
        materializer: Materializer
    ): Future[ServerBinding]
  }

  val ServerBuilderBindFlow: Binder = new Binder {
    override def name: String = "pekko2-server-builder-bind-flow"
    override def bind(port: Int)(implicit
        system: ActorSystem,
        materializer: Materializer
    ): Future[ServerBinding] = {
      import materializer.executionContext
      Http()
        .newServerAt("localhost", port)
        .withMaterializer(materializer)
        .bindFlow(route)
    }
  }

  val ServerBuilderBind: Binder = new Binder {
    override def name: String = "pekko2-server-builder-bind"
    override def bind(port: Int)(implicit
        system: ActorSystem,
        materializer: Materializer
    ): Future[ServerBinding] = {
      import materializer.executionContext
      Http()
        .newServerAt("localhost", port)
        .withMaterializer(materializer)
        .bind(asyncHandler)
    }
  }

  val ServerBuilderBindSync: Binder = new Binder {
    override def name: String = "pekko2-server-builder-bind-sync"
    override def bind(port: Int)(implicit
        system: ActorSystem,
        materializer: Materializer
    ): Future[ServerBinding] = {
      Http()
        .newServerAt("localhost", port)
        .withMaterializer(materializer)
        .bindSync(syncHandler)
    }
  }

  val ServerBuilderBindHttp2: Binder = new Binder {
    override def name: String = "pekko2-server-builder-bind-http2"
    override def bind(port: Int)(implicit
        system: ActorSystem,
        materializer: Materializer
    ): Future[ServerBinding] = {
      import materializer.executionContext
      Http()
        .newServerAt("localhost", port)
        .withMaterializer(materializer)
        .adaptSettings(_.withEnableHttp2(true))
        .bind(asyncHandler)
    }
  }

  private val exceptionHandler = ExceptionHandler { case e: Exception =>
    val span = activeSpan()
    if (span != null) {
      TraceUtils.handleException(span, e)
    }
    complete(HttpResponse(status = StatusCodes.InternalServerError, entity = e.getMessage))
  }

  def route(implicit ec: ExecutionContext): Route = handleExceptions(exceptionHandler) {
    get {
      path("success") {
        complete(HttpResponse(status = StatusCodes.OK, entity = "success"))
      } ~ path("error-status") {
        complete(
          HttpResponse(status = StatusCodes.InternalServerError, entity = "controller error")
        )
      } ~ path("exception") {
        throw new Exception("controller exception")
      } ~ pathPrefix("injected-id") {
        path("ping" / IntNumber) { id =>
          val traceId = AgentTracer.activeSpan().getTraceId
          complete(s"pong $id -> $traceId")
        }
      }
    }
  }

  val syncHandler: HttpRequest => HttpResponse = { case HttpRequest(GET, uri: Uri, _, _, _) =>
    uri.path.toString() match {
      case "/success"      => HttpResponse(status = StatusCodes.OK, entity = "success")
      case "/error-status" =>
        HttpResponse(status = StatusCodes.InternalServerError, entity = "controller error")
      case "/exception" => throw new Exception("controller exception")
      case path if path.startsWith("/injected-id/ping/") =>
        val id      = path.stripPrefix("/injected-id/ping/").toInt
        val traceId = AgentTracer.activeSpan().getTraceId
        HttpResponse(status = StatusCodes.OK, entity = s"pong $id -> $traceId")
      case _ =>
        HttpResponse(status = StatusCodes.NotFound, entity = "not found")
    }
  }

  def asyncHandler(implicit ec: ExecutionContext): HttpRequest => Future[HttpResponse] = {
    request =>
      Future {
        syncHandler(request)
      }
  }
}
