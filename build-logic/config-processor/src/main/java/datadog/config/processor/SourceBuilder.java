package datadog.config.processor;

import static java.util.Arrays.asList;

import java.util.Arrays;
import java.util.List;

/**
 * Writes Java source line by line, breaking long statements as google-java-format does for the
 * shapes generated code uses: calls, method chains and conditional expressions.
 */
final class SourceBuilder {
  private static final int MAX_WIDTH = 100;

  /** The indentation of a block. */
  private static final int BLOCK_INDENT = 2;

  /** The indentation of a continuation line. */
  private static final int CONTINUATION_INDENT = 4;

  private final StringBuilder source = new StringBuilder();
  private int indent;

  /**
   * Writes a line at the current indentation.
   *
   * @param text the line, or an empty string for a blank line
   * @return this builder
   */
  SourceBuilder line(String text) {
    if (!text.isEmpty()) {
      this.source.append(spaces(this.indent)).append(text);
    }
    this.source.append('\n');
    return this;
  }

  /**
   * Writes the opening line of a block and indents the next lines.
   *
   * @param text the line before the opening brace
   * @return this builder
   */
  SourceBuilder open(String text) {
    line(text + " {");
    this.indent += BLOCK_INDENT;
    return this;
  }

  /**
   * Closes a block.
   *
   * @return this builder
   */
  SourceBuilder close() {
    this.indent -= BLOCK_INDENT;
    return line("}");
  }

  /**
   * Writes a statement, such as a return, breaking its expression if it is too long.
   *
   * @param prefix the text before the expression, such as {@code return }
   * @param expression the expression
   * @return this builder
   */
  SourceBuilder statement(String prefix, Expr expression) {
    return line(prefix + expression.layout(this.indent + prefix.length(), this.indent, 1) + ";");
  }

  /**
   * Writes a declaration or assignment, breaking after {@code =} first if it is too long.
   *
   * @param left the text before {@code =}
   * @param expression the assigned expression
   * @return this builder
   */
  SourceBuilder assignment(String left, Expr expression) {
    String flat = left + " = " + expression.flat() + ";";
    if (fits(this.indent, flat, 0)) {
      return line(flat);
    }
    int continuation = this.indent + CONTINUATION_INDENT;
    line(left + " =");
    this.source
        .append(spaces(continuation))
        .append(expression.layout(continuation, continuation, 1))
        .append(";\n");
    return this;
  }

  @Override
  public String toString() {
    return this.source.toString();
  }

  private static boolean fits(int column, String text, int trailing) {
    return column + text.length() + trailing <= MAX_WIDTH;
  }

  private static String spaces(int count) {
    char[] spaces = new char[count];
    Arrays.fill(spaces, ' ');
    return new String(spaces);
  }

  /** An expression that is written on one line when it fits, else broken over several lines. */
  abstract static class Expr {
    /**
     * Returns an expression that never breaks.
     *
     * @param text the source of the expression
     * @return the expression
     */
    static Expr text(String text) {
      return new Text(text);
    }

    /**
     * Returns a call, which breaks with one argument per line.
     *
     * @param head the source before the parenthesis, such as {@code describe} or {@code .member}
     * @param arguments the arguments
     * @return the expression
     */
    static Expr call(String head, List<Expr> arguments) {
      return new Call(head, arguments);
    }

    /**
     * Returns a call, which breaks with one argument per line.
     *
     * @param head the source before the parenthesis
     * @param arguments the arguments
     * @return the expression
     */
    static Expr call(String head, Expr... arguments) {
      return new Call(head, asList(arguments));
    }

    /**
     * Returns a method chain, which breaks with one call per line.
     *
     * @param first the receiver, such as {@code KeySpec.builder(...)}
     * @param calls the chained calls, whose heads start with a dot
     * @return the expression
     */
    static Expr chain(Expr first, List<Expr> calls) {
      return new Chain(first, calls);
    }

    /**
     * Returns a conditional expression, which breaks before {@code ?} and {@code :}.
     *
     * @param condition the condition
     * @param ifTrue the value if the condition holds
     * @param ifFalse the value otherwise
     * @return the expression
     */
    static Expr conditional(Expr condition, Expr ifTrue, Expr ifFalse) {
      return new Conditional(condition, ifTrue, ifFalse);
    }

    /** Returns the expression on one line. */
    abstract String flat();

    /** Returns the expression broken over several lines, continuation lines from {@code indent}. */
    abstract String broken(int column, int indent, int trailing);

    /** Returns the expression on one line if it fits from {@code column}, else broken. */
    final String layout(int column, int indent, int trailing) {
      String flat = flat();
      return fits(column, flat, trailing) ? flat : broken(column, indent, trailing);
    }
  }

  private static final class Text extends Expr {
    private final String text;

    Text(String text) {
      this.text = text;
    }

    @Override
    String flat() {
      return this.text;
    }

    @Override
    String broken(int column, int indent, int trailing) {
      return this.text;
    }
  }

  private static final class Call extends Expr {
    private final String head;
    private final List<Expr> arguments;

    Call(String head, List<Expr> arguments) {
      this.head = head;
      this.arguments = arguments;
    }

    @Override
    String flat() {
      StringBuilder flat = new StringBuilder(this.head).append('(');
      for (int i = 0; i < this.arguments.size(); i++) {
        flat.append(i == 0 ? "" : ", ").append(this.arguments.get(i).flat());
      }
      return flat.append(')').toString();
    }

    @Override
    String broken(int column, int indent, int trailing) {
      if (this.arguments.isEmpty()) {
        return flat();
      }
      int argumentIndent = indent + CONTINUATION_INDENT;
      StringBuilder broken = new StringBuilder(this.head).append('(');
      for (int i = 0; i < this.arguments.size(); i++) {
        boolean last = i == this.arguments.size() - 1;
        broken
            .append('\n')
            .append(spaces(argumentIndent))
            .append(
                this.arguments
                    .get(i)
                    .layout(argumentIndent, argumentIndent, last ? 1 + trailing : 1))
            .append(last ? ")" : ",");
      }
      return broken.toString();
    }
  }

  private static final class Chain extends Expr {
    private final Expr first;
    private final List<Expr> calls;

    Chain(Expr first, List<Expr> calls) {
      this.first = first;
      this.calls = calls;
    }

    @Override
    String flat() {
      StringBuilder flat = new StringBuilder(this.first.flat());
      for (Expr call : this.calls) {
        flat.append(call.flat());
      }
      return flat.toString();
    }

    @Override
    String broken(int column, int indent, int trailing) {
      int callIndent = indent + CONTINUATION_INDENT;
      StringBuilder broken = new StringBuilder(this.first.layout(column, indent, 0));
      for (int i = 0; i < this.calls.size(); i++) {
        boolean last = i == this.calls.size() - 1;
        broken
            .append('\n')
            .append(spaces(callIndent))
            .append(this.calls.get(i).layout(callIndent, callIndent, last ? trailing : 0));
      }
      return broken.toString();
    }
  }

  private static final class Conditional extends Expr {
    private final Expr condition;
    private final Expr ifTrue;
    private final Expr ifFalse;

    Conditional(Expr condition, Expr ifTrue, Expr ifFalse) {
      this.condition = condition;
      this.ifTrue = ifTrue;
      this.ifFalse = ifFalse;
    }

    @Override
    String flat() {
      return this.condition.flat() + " ? " + this.ifTrue.flat() + " : " + this.ifFalse.flat();
    }

    @Override
    String broken(int column, int indent, int trailing) {
      int branchIndent = indent + CONTINUATION_INDENT;
      String ifTrue = "\n" + spaces(branchIndent) + "? ";
      String ifFalse = "\n" + spaces(branchIndent) + ": ";
      return this.condition.layout(column, indent, 0)
          + ifTrue
          + this.ifTrue.layout(ifTrue.length() - 1, branchIndent, 0)
          + ifFalse
          + this.ifFalse.layout(ifFalse.length() - 1, branchIndent, trailing);
    }
  }
}
