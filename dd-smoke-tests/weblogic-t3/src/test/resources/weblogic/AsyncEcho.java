package probe;

import java.util.concurrent.Future;
import javax.ejb.Remote;

@Remote
public interface AsyncEcho {
  void prepare(String providerUrl) throws Exception;

  Future<String> asyncNested();

  void fireAndForget(String marker);

  String recorded(String marker);

  String executorNested() throws Exception;

  Future<String> asyncChain() throws Exception;

  Future<String> asyncLeaf();
}
