package com.datadog.profiling.uploader;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import io.airlift.compress.zstd.ZstdOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pool of resettable {@link ZstdOutputStream} instances backed by a {@link SoftReference}.
 *
 * <p>{@code aircompressor}'s {@link ZstdOutputStream} allocates ~1.5 MiB of compression tables and
 * buffers on construction (plus an internal uncompressed buffer up to 4 MiB) and does not expose a
 * {@code reset(OutputStream)} method. Pooling a single soft-referenced instance eliminates repeated
 * per-upload allocations while allowing the GC to reclaim the buffers under memory pressure.
 */
final class ReusableZstdOutputStream extends OutputStream {
  private static final Logger log = LoggerFactory.getLogger(ReusableZstdOutputStream.class);

  private static final FieldHandles HANDLES = FieldHandles.init();
  private static final AtomicReference<SoftReference<State>> POOL = new AtomicReference<>();

  private State state;
  private volatile boolean failed;

  private ReusableZstdOutputStream(State state) {
    this.state = state;
  }

  /**
   * Returns a Zstd {@link OutputStream} writing to {@code out}, reusing pooled compression state
   * when supported or falling back to a fresh {@link ZstdOutputStream}.
   */
  static OutputStream create(@Nonnull OutputStream out) throws IOException {
    Objects.requireNonNull(out, "outputStream is null");
    if (HANDLES == null) {
      return new ZstdOutputStream(out);
    }
    State state = acquire();
    if (state == null) {
      try {
        state = State.create(HANDLES);
      } catch (IllegalAccessException e) {
        log.debug("Failed to initialize reusable ZstdOutputStream, falling back", e);
        return new ZstdOutputStream(out);
      }
    }
    state.attach(out);
    return new ReusableZstdOutputStream(state);
  }

  private static State acquire() {
    SoftReference<State> ref = POOL.getAndSet(null);
    return ref != null ? ref.get() : null;
  }

  static void clearPoolForTesting() {
    POOL.set(null);
  }

  static boolean isReuseSupported() {
    return HANDLES != null;
  }

  @Override
  public void write(int b) throws IOException {
    State s = this.state;
    if (s == null) {
      throw new IOException("Stream is closed");
    }
    try {
      s.zstdStream.write(b);
    } catch (Throwable t) {
      failed = true;
      throw t;
    }
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    State s = this.state;
    if (s == null) {
      throw new IOException("Stream is closed");
    }
    try {
      s.zstdStream.write(b, off, len);
    } catch (Throwable t) {
      failed = true;
      throw t;
    }
  }

  @Override
  public void flush() throws IOException {
    State s = this.state;
    if (s != null) {
      s.zstdStream.flush();
    }
  }

  @Override
  public void close() throws IOException {
    State s = this.state;
    if (s == null) {
      return;
    }
    this.state = null;
    try {
      s.zstdStream.close();
    } catch (Throwable t) {
      failed = true;
      throw t;
    } finally {
      s.detach();
      if (!failed && s.reset(HANDLES)) {
        POOL.compareAndSet(null, new SoftReference<>(s));
      }
    }
  }

  /** Delegate stream allowing {@link ZstdOutputStream} to be retargeted across uploads. */
  private static final class SwappableOutputStream extends OutputStream {
    private OutputStream target;

    void setTarget(@Nullable OutputStream target) {
      this.target = target;
    }

    @Override
    public void write(int b) throws IOException {
      target.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      target.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
      target.close();
    }
  }

  /** Reusable {@link ZstdOutputStream} and direct references to its resettable internal state. */
  private static final class State {
    final SwappableOutputStream target;
    final ZstdOutputStream zstdStream;
    final Object offsets;
    final Object blockState;
    final int[] hashTable;
    final int[] chainTable;
    final Object sequenceStore;
    final Object huffmanContext;
    final Object huffmanTableA;
    final Object huffmanTableB;
    final byte[] huffmanBitsA;
    final byte[] huffmanBitsB;

    private State(
        SwappableOutputStream target,
        ZstdOutputStream zstdStream,
        Object offsets,
        Object blockState,
        int[] hashTable,
        int[] chainTable,
        Object sequenceStore,
        Object huffmanContext,
        Object huffmanTableA,
        Object huffmanTableB,
        byte[] huffmanBitsA,
        byte[] huffmanBitsB) {
      this.target = target;
      this.zstdStream = zstdStream;
      this.offsets = offsets;
      this.blockState = blockState;
      this.hashTable = hashTable;
      this.chainTable = chainTable;
      this.sequenceStore = sequenceStore;
      this.huffmanContext = huffmanContext;
      this.huffmanTableA = huffmanTableA;
      this.huffmanTableB = huffmanTableB;
      this.huffmanBitsA = huffmanBitsA;
      this.huffmanBitsB = huffmanBitsB;
    }

    static State create(FieldHandles h) throws IOException, IllegalAccessException {
      SwappableOutputStream target = new SwappableOutputStream();
      ZstdOutputStream zstdStream = new ZstdOutputStream(target);
      Object context = h.zstdContext.get(zstdStream);
      Object offsets = h.contextOffsets.get(context);
      Object blockState = h.contextBlockState.get(context);
      int[] hashTable = (int[]) h.blockStateHashTable.get(blockState);
      int[] chainTable = (int[]) h.blockStateChainTable.get(blockState);
      Object sequenceStore = h.contextSequenceStore.get(context);
      Object huffmanContext = h.contextHuffmanContext.get(context);
      Object huffmanTableA = h.huffmanPreviousTable.get(huffmanContext);
      Object huffmanTableB = h.huffmanTemporaryTable.get(huffmanContext);
      byte[] huffmanBitsA = (byte[]) h.huffmanTableNumberOfBits.get(huffmanTableA);
      byte[] huffmanBitsB = (byte[]) h.huffmanTableNumberOfBits.get(huffmanTableB);
      return new State(
          target,
          zstdStream,
          offsets,
          blockState,
          hashTable,
          chainTable,
          sequenceStore,
          huffmanContext,
          huffmanTableA,
          huffmanTableB,
          huffmanBitsA,
          huffmanBitsB);
    }

    void attach(OutputStream out) {
      target.setTarget(out);
    }

    void detach() {
      target.setTarget(null);
    }

    @SuppressForbidden // All mutated fields are verified non-final during FieldHandles
    // initialization
    boolean reset(FieldHandles h) {
      try {
        // Restore ZstdOutputStream frame state while retaining allocated buffers
        h.zstdPartialHash.set(zstdStream, null);
        h.zstdUncompressedOffset.setInt(zstdStream, 0);
        h.zstdUncompressedPosition.setInt(zstdStream, 0);
        h.zstdClosed.setBoolean(zstdStream, false);

        // Restore RepeatedOffsets initial defaults (offset0 = 1, offset1 = 4)
        h.offsetsOffset0.setInt(offsets, 1);
        h.offsetsOffset1.setInt(offsets, 4);
        h.offsetsTempOffset0.setInt(offsets, 0);
        h.offsetsTempOffset1.setInt(offsets, 0);

        // Zero match-finder tables and reset windowBaseOffset so subsequent frames match from 0
        Arrays.fill(hashTable, 0);
        Arrays.fill(chainTable, 0);
        h.blockStateWindowBaseOffset.setInt(blockState, 0);

        // Reset SequenceStore cursors
        h.seqLiteralsLength.setInt(sequenceStore, 0);
        h.seqSequenceCount.setInt(sequenceStore, 0);
        h.seqLongLengthField.set(sequenceStore, null);
        h.seqLongLengthPosition.setInt(sequenceStore, 0);

        // Clear HuffmanCompressionContext so the next frame never emits treeless literal blocks
        // referencing a prior frame's Huffman table
        h.huffmanPreviousTable.set(huffmanContext, huffmanTableA);
        h.huffmanTemporaryTable.set(huffmanContext, huffmanTableB);
        h.huffmanPreviousCandidate.set(huffmanContext, huffmanTableA);
        h.huffmanTemporaryCandidate.set(huffmanContext, huffmanTableB);
        resetHuffmanTable(h, huffmanTableA, huffmanBitsA);
        resetHuffmanTable(h, huffmanTableB, huffmanBitsB);
        return true;
      } catch (IllegalAccessException e) {
        log.debug("Failed to reset reusable ZstdOutputStream state", e);
        return false;
      }
    }

    @SuppressForbidden // All mutated fields are verified non-final during FieldHandles
    // initialization
    private static void resetHuffmanTable(FieldHandles h, Object table, byte[] numberOfBits)
        throws IllegalAccessException {
      h.huffmanTableMaxSymbol.setInt(table, 0);
      h.huffmanTableMaxNumberOfBits.setInt(table, 0);
      Arrays.fill(numberOfBits, (byte) 0);
    }
  }

  /**
   * Reflective field handles resolved via {@link ZstdOutputStream}{@code .class} and field types
   * (no hardcoded class names, so package relocation is handled transparently).
   */
  static final class FieldHandles {
    final Field zstdContext;
    final Field zstdPartialHash;
    final Field zstdUncompressedOffset;
    final Field zstdUncompressedPosition;
    final Field zstdClosed;

    final Field contextOffsets;
    final Field contextBlockState;
    final Field contextSequenceStore;
    final Field contextHuffmanContext;

    final Field offsetsOffset0;
    final Field offsetsOffset1;
    final Field offsetsTempOffset0;
    final Field offsetsTempOffset1;

    final Field blockStateHashTable;
    final Field blockStateChainTable;
    final Field blockStateWindowBaseOffset;

    final Field seqLiteralsLength;
    final Field seqSequenceCount;
    final Field seqLongLengthField;
    final Field seqLongLengthPosition;

    final Field huffmanPreviousTable;
    final Field huffmanTemporaryTable;
    final Field huffmanPreviousCandidate;
    final Field huffmanTemporaryCandidate;

    final Field huffmanTableNumberOfBits;
    final Field huffmanTableMaxSymbol;
    final Field huffmanTableMaxNumberOfBits;

    private FieldHandles() throws NoSuchFieldException {
      zstdContext = readOnlyField(ZstdOutputStream.class, "context", null);
      zstdPartialHash = mutableField(ZstdOutputStream.class, "partialHash", null);
      zstdUncompressedOffset =
          mutableField(ZstdOutputStream.class, "uncompressedOffset", int.class);
      zstdUncompressedPosition =
          mutableField(ZstdOutputStream.class, "uncompressedPosition", int.class);
      zstdClosed = mutableField(ZstdOutputStream.class, "closed", boolean.class);

      Class<?> contextClass = zstdContext.getType();
      contextOffsets = readOnlyField(contextClass, "offsets", null);
      contextBlockState = readOnlyField(contextClass, "blockCompressionState", null);
      contextSequenceStore = readOnlyField(contextClass, "sequenceStore", null);
      contextHuffmanContext = readOnlyField(contextClass, "huffmanContext", null);

      Class<?> offsetsClass = contextOffsets.getType();
      offsetsOffset0 = mutableField(offsetsClass, "offset0", int.class);
      offsetsOffset1 = mutableField(offsetsClass, "offset1", int.class);
      offsetsTempOffset0 = mutableField(offsetsClass, "tempOffset0", int.class);
      offsetsTempOffset1 = mutableField(offsetsClass, "tempOffset1", int.class);

      Class<?> blockStateClass = contextBlockState.getType();
      blockStateHashTable = readOnlyField(blockStateClass, "hashTable", int[].class);
      blockStateChainTable = readOnlyField(blockStateClass, "chainTable", int[].class);
      blockStateWindowBaseOffset = mutableField(blockStateClass, "windowBaseOffset", int.class);

      Class<?> seqStoreClass = contextSequenceStore.getType();
      seqLiteralsLength = mutableField(seqStoreClass, "literalsLength", int.class);
      seqSequenceCount = mutableField(seqStoreClass, "sequenceCount", int.class);
      seqLongLengthField = mutableField(seqStoreClass, "longLengthField", null);
      seqLongLengthPosition = mutableField(seqStoreClass, "longLengthPosition", int.class);

      Class<?> huffmanContextClass = contextHuffmanContext.getType();
      huffmanPreviousTable = mutableField(huffmanContextClass, "previousTable", null);
      huffmanTemporaryTable = mutableField(huffmanContextClass, "temporaryTable", null);
      huffmanPreviousCandidate = mutableField(huffmanContextClass, "previousCandidate", null);
      huffmanTemporaryCandidate = mutableField(huffmanContextClass, "temporaryCandidate", null);

      Class<?> huffmanTableClass = huffmanPreviousTable.getType();
      huffmanTableNumberOfBits = readOnlyField(huffmanTableClass, "numberOfBits", byte[].class);
      huffmanTableMaxSymbol = mutableField(huffmanTableClass, "maxSymbol", int.class);
      huffmanTableMaxNumberOfBits = mutableField(huffmanTableClass, "maxNumberOfBits", int.class);
    }

    static FieldHandles init() {
      try {
        return new FieldHandles();
      } catch (Throwable t) {
        log.debug("Reusable ZstdOutputStream unavailable; falling back to per-upload instances", t);
        return null;
      }
    }

    private static Field readOnlyField(Class<?> clazz, String name, @Nullable Class<?> expectedType)
        throws NoSuchFieldException {
      return declaredField(clazz, name, expectedType, false);
    }

    private static Field mutableField(Class<?> clazz, String name, @Nullable Class<?> expectedType)
        throws NoSuchFieldException {
      return declaredField(clazz, name, expectedType, true);
    }

    static Field declaredField(
        Class<?> clazz, String name, @Nullable Class<?> expectedType, boolean requireMutable)
        throws NoSuchFieldException {
      Field field = clazz.getDeclaredField(name);
      if ((expectedType != null && field.getType() != expectedType)
          || (requireMutable && Modifier.isFinal(field.getModifiers()))) {
        throw new NoSuchFieldException(clazz.getName() + "." + name + " has unexpected signature");
      }
      field.setAccessible(true);
      return field;
    }
  }
}
