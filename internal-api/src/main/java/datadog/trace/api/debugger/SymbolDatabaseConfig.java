package datadog.trace.api.debugger;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;

/** The Symbol Database settings: the upload switch and how the symbols are batched and sent. */
@ConfigGroup
public abstract class SymbolDatabaseConfig {
  /** The key of the Symbol Database settings, to load them from a config. */
  public static final ConfigGroupKey<SymbolDatabaseConfig> SYMBOL_DATABASE_CONFIG_DESC =
      SymbolDatabaseConfigDescriptor.INSTANCE;

  /**
   * Tells whether the symbols are uploaded. Dynamic Instrumentation also starts the uploads unless
   * the key is explicitly disabled.
   *
   * @return whether the Symbol Database is enabled
   */
  @ConfigKey("DD_SYMBOL_DATABASE_UPLOAD_ENABLED")
  public abstract boolean enabled();

  /**
   * Tells whether the symbols are extracted at startup, without waiting for Remote Configuration to
   * request them.
   *
   * @return whether the upload is forced
   */
  @ConfigKey("DD_INTERNAL_FORCE_SYMBOL_DATABASE_UPLOAD")
  public abstract boolean forceUpload();

  /**
   * Returns the number of classes whose symbols are sent together.
   *
   * @return the number of classes
   */
  @ConfigKey("DD_SYMBOL_DATABASE_FLUSH_THRESHOLD")
  public abstract int flushThreshold();

  /**
   * Tells whether the symbol uploads are compressed.
   *
   * @return whether the uploads are compressed
   */
  @ConfigKey("DD_SYMBOL_DATABASE_COMPRESSED")
  public abstract boolean compressed();
}
