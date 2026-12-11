package normalizedroute;

import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;

/**
 * JAX-RS routes for the normalized route tests, outside the agent-ignored datadog.trace package.
 */
@Path("/")
public class NormalizedRouteResource {
  @GET
  @Path("files/{name}.json")
  public String file(@PathParam("name") String name) {
    return name;
  }

  @GET
  @Path("three/{a}-{b}-{c}")
  public String three(@PathParam("a") String a) {
    return a;
  }

  @GET
  @Path("users/user-{id}")
  public String user(@PathParam("id") String id) {
    return id;
  }

  @GET
  @Path("regex/{id: [0-9]+}")
  public String regex(@PathParam("id") String id) {
    return id;
  }

  @GET
  @Path("catch-all/{path: .*}")
  public String catchAll(@PathParam("path") String path) {
    return "[" + path + "]";
  }

  @GET
  @Path("param-names/{user-id}/{user_id}")
  public String paramNames(@PathParam("user-id") String first) {
    return first;
  }

  @GET
  @Path("encoded/café")
  public String encoded() {
    return "encoded";
  }

  /**
   * Calls {@link #target(String)} directly, so its route is not the one dispatched.
   */
  @GET
  @Path("delegate/{id}")
  public String delegate(@PathParam("id") String id) {
    return target(id);
  }

  @GET
  @Path("target/{x}")
  public String target(@PathParam("x") String x) {
    return x;
  }

  /**
   * Sub-resource locator: a route but no http method.
   */
  @Path("locator/{id}")
  public SubResource locator() {
    return new SubResource();
  }

  /**
   * The sub-resource {@link #locator()} returns.
   */
  public static class SubResource {
    @GET
    @Path("{name}")
    public String get(@PathParam("name") String name) {
      return name;
    }
  }
}
