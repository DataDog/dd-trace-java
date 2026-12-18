package datadog.trace.api;

import datadog.trace.api.TagMap.EntryReader;

/**
 * The form a bulk tag read collects its values in: the stored objects ({@code getTags}) or their
 * string forms ({@code getTagStrings}). It lets one store loop serve both forms; it isn't meant as
 * an extension point.
 *
 * <p>A value reaches a type from whichever representation its holder keeps, so the conversion can
 * take the cheapest route: a stored {@link EntryReader} (no boxing for a primitive entry) or a raw
 * stored {@code Object}. Neither is ever passed null: a missing tag is never converted.
 *
 * <p>The set of types is closed: the constructor is package-private and the instances are the two
 * constants here.
 */
public abstract class TagType<T> {
  /** The values as stored: the same objects {@code getTag} returns. */
  public static final TagType<Object> OBJECT =
      new TagType<Object>() {
        @Override
        public Object[] newArray(int size) {
          return new Object[size];
        }

        @Override
        public Object asType(Object value) {
          return value;
        }

        @Override
        public Object asType(EntryReader entry) {
          return entry.objectValue();
        }
      };

  /** Each value's string form, as {@code String.valueOf} would give it. */
  public static final TagType<String> STRING =
      new TagType<String>() {
        @Override
        public String[] newArray(int size) {
          return new String[size];
        }

        @Override
        public String asType(Object value) {
          return value.toString();
        }

        @Override
        public String asType(EntryReader entry) {
          return entry.stringValue();
        }
      };

  TagType() {}

  /** A new array of this type, to collect {@code size} values in. */
  public abstract T[] newArray(int size);

  /** A raw stored value in this form. */
  public abstract T asType(Object value);

  /** A stored entry's value in this form; the entry is only read during the call. */
  public abstract T asType(EntryReader entry);
}
