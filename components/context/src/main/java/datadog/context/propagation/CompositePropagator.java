package datadog.context.propagation;

import datadog.context.Context;
import java.util.ArrayList;
import java.util.function.BiConsumer;
import javax.annotation.Nullable;

class CompositePropagator implements Propagator {
  private final Propagator[] propagators;

  CompositePropagator(Propagator[] propagators) {
    this.propagators = propagators;
  }

  @Override
  public <C> void inject(Context context, C carrier, CarrierSetter<C> setter) {
    for (int i = this.propagators.length - 1; i >= 0; i--) {
      this.propagators[i].inject(context, carrier, setter);
    }
  }

  @Override
  public <C> Context extract(Context context, C carrier, CarrierVisitor<C> visitor) {
    // Extract and cache carrier key/value pairs
    CarrierCache carrierCache = new CarrierCache();
    visitor.forEachKeyValue(carrier, carrierCache);
    // Run the multiple extractions on cache
    for (Propagator propagator : this.propagators) {
      context = propagator.extract(context, carrierCache, carrierCache);
    }
    return context;
  }

  static class CarrierCache
      implements BiConsumer<String, String>, CarrierVisitor<CarrierCache>, CachedCarrier {
    /** Cached key/values from carrier (even indexes are keys, odd indexes are values). */
    private final ArrayList<String> keysAndValues;

    public CarrierCache() {
      this.keysAndValues = new ArrayList<>(32);
    }

    @Override
    public void accept(String key, String value) {
      this.keysAndValues.add(key);
      this.keysAndValues.add(value);
    }

    @Override
    public void forEachKeyValue(CarrierCache carrier, BiConsumer<String, String> visitor) {
      ArrayList<String> list = carrier.keysAndValues;
      for (int i = 0, limit = list.size() - 1; i < limit; i += 2) {
        visitor.accept(list.get(i), list.get(i + 1));
      }
    }

    @Override
    public int pairCount() {
      return this.keysAndValues.size() >>> 1;
    }

    @Override
    @Nullable
    public String key(int index) {
      return this.keysAndValues.get(index << 1);
    }

    @Override
    @Nullable
    public String value(int index) {
      return this.keysAndValues.get((index << 1) + 1);
    }
  }
}
