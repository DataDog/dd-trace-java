import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.Http.ServerBinding
import org.apache.pekko.http.scaladsl.model.HttpMethods.GET
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server._
import org.apache.pekko.http.scaladsl.util.FastFuture.EnhancedFuture
import org.apache.pekko.stream.Materializer
import datadog.trace.agent.test.base.HttpServerTest.ServerEndpoint._
import datadog.trace.agent.test.base.{HttpServer, HttpServerTest}
import datadog.trace.agent.test.utils.TraceUtils
import datadog.trace.bootstrap.instrumentation.api.AgentTracer
import datadog.trace.bootstrap.instrumentation.api.AgentTracer.activeSpan
import groovy.lang.Closure

import java.net.URI
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.language.postfixOps
import scala.util.control.NonFatal

class PekkoHttp2TestWebServer(binder: PekkoHttp2TestWebServer.Binder) extends HttpServer {
  implicit val system: ActorSystem               = ActorSystem(binder.name)
  implicit val materializer: Materializer        = Materializer(system)
  private var port: Int                          = 0
  private var portBinding: Future[ServerBinding] = _

  override def start(): Unit = {
    portBinding = Await.ready(binder.bind(0), 10 seconds)
    port = portBinding.value.get.get.localAddress.getPort
  }

  override def stop(): Unit = {
    import materializer.executionContext
    Await.ready(
      portBinding
        .flatMap(_.unbind())
        .flatMap(_ => system.terminate()),
      10 seconds
    )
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
      span.finish()
    }
    complete(HttpResponse(status = EXCEPTION.getStatus, entity = e.getMessage))
  }

  private def withController: Directive0 = Directive[Unit] { inner => ctx =>
    def handleException: PartialFunction[Throwable, Future[RouteResult]] =
      exceptionHandler andThen (_(ctx.withAcceptAll))

    val uri      = ctx.request.uri
    val endpoint = HttpServerTest.ServerEndpoint.forPath(uri.path.toString())
    HttpServerTest.controller(
      endpoint,
      new Closure[Future[RouteResult]](()) {
        def doCall(): Future[RouteResult] = {
          try
            inner(())(ctx).fast
              .recoverWith(handleException)(ctx.executionContext)
          catch {
            case NonFatal(e) =>
              handleException.applyOrElse[Throwable, Future[RouteResult]](e, throw _)
          }
        }
      }
    )
  }

  private val defaultHeader =
    RawHeader(HttpServerTest.getIG_RESPONSE_HEADER, HttpServerTest.getIG_RESPONSE_HEADER_VALUE)

  def route(implicit ec: ExecutionContext): Route = withController {
    respondWithDefaultHeader(defaultHeader) {
      get {
        path(SUCCESS.relativePath) {
          complete(HttpResponse(status = SUCCESS.getStatus, entity = SUCCESS.getBody))
        } ~ path(FORWARDED.relativePath) {
          headerValueByName("x-forwarded-for") { address =>
            complete(HttpResponse(status = FORWARDED.getStatus, entity = address))
          }
        } ~ path(
          QUERY_PARAM.relativePath | QUERY_ENCODED_BOTH.relativePath | QUERY_ENCODED_QUERY.relativePath
        ) {
          parameter("some") { query =>
            complete(HttpResponse(status = QUERY_PARAM.getStatus, entity = s"some=$query"))
          }
        } ~ path(REDIRECT.relativePath) {
          redirect(Uri(REDIRECT.getBody), StatusCodes.Found)
        } ~ path(ERROR.relativePath) {
          complete(HttpResponse(status = ERROR.getStatus, entity = ERROR.getBody))
        } ~ path(EXCEPTION.relativePath) {
          throw new Exception(EXCEPTION.getBody)
        } ~ pathPrefix("injected-id") {
          path("ping" / IntNumber) { id =>
            val traceId = AgentTracer.activeSpan().getTraceId
            complete(s"pong $id -> $traceId")
          } ~ path("fing" / IntNumber) { id =>
            onSuccess(Future {
              Thread.sleep(10)
              id
            }) { fid =>
              val traceId = AgentTracer.activeSpan().getTraceId
              complete(s"fong $fid -> $traceId")
            }
          }
        }
      }
    }
  }

  val syncHandler: HttpRequest => HttpResponse = { case HttpRequest(GET, uri: Uri, _, _, _) =>
    val path     = uri.path.toString()
    val endpoint = HttpServerTest.ServerEndpoint.forPath(path)
    HttpServerTest
      .controller(
        endpoint,
        new Closure[HttpResponse](()) {
          def doCall(): HttpResponse = {
            val resp = HttpResponse(status = endpoint.getStatus)
            endpoint match {
              case SUCCESS   => resp.withEntity(endpoint.getBody)
              case FORWARDED => resp.withEntity(endpoint.getBody)
              case QUERY_PARAM | QUERY_ENCODED_BOTH | QUERY_ENCODED_QUERY =>
                resp.withEntity(uri.queryString().orNull)
              case REDIRECT  => resp.withHeaders(headers.Location(endpoint.getBody))
              case ERROR     => resp.withEntity(endpoint.getBody)
              case EXCEPTION => throw new Exception(endpoint.getBody)
              case _         =>
                if (path.startsWith("/injected-id/")) {
                  val groups = path.split('/')
                  if (groups.size == 4) {
                    val traceId = AgentTracer.activeSpan().getTraceId
                    val id      = groups(3).toInt
                    groups(2) match {
                      case "ping" => return HttpResponse(entity = s"pong $id -> $traceId")
                      case "fing" => return HttpResponse(entity = s"fong $id -> $traceId")
                      case _      =>
                    }
                  }
                }
                HttpResponse(status = NOT_FOUND.getStatus).withEntity(NOT_FOUND.getBody)
            }
          }
        }
      )
      .withDefaultHeaders(defaultHeader)
  }

  def asyncHandler(implicit ec: ExecutionContext): HttpRequest => Future[HttpResponse] = {
    request =>
      Future {
        syncHandler(request)
      }
  }
}
