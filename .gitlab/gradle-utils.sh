#!/usr/bin/env bash

collapse_gradle_stacktraces() (
  # Count UTF-8 bytes and stream each section without storing its contents.
  LC_ALL=C exec awk -v prefix="gradle_exception_${BASHPID:-$$}" -v timestamp="$(date +%s)" '
    BEGIN {
      limit = 64 * 1024
      separator = "=============================================================================="
    }

    function close_section() {
      if (section_bytes) {
        printf "\033[0Ksection_end:%s:%s\r\033[0K\n", timestamp, section
        section_bytes = 0
      }
    }

    function print_folded(line,    bytes) {
      line = "\033[31m" line "\033[39m"
      bytes = length(line) + 1
      if (section_bytes + bytes > limit) {
        close_section()
      }
      if (bytes <= limit) {
        if (!section_bytes) {
          section = prefix "_" ++count
          printf "\033[0Ksection_start:%s:%s[collapsed=true]\r\033[0KGradle stacktrace\n", timestamp, section
        }
        section_bytes += bytes
      }
      print line
    }

    function print_report_line(line,    text, frame, blank) {
      text = line
      if (index(text, "\033")) {
        gsub(/\033\[[0-9;]*m/, "", text)
      }

      if (in_exception) {
        frame = text ~ /^[[:space:]]*(at [^[:space:]]+\(.*\)|[.][.][.] [0-9]+ more|(Caused by: |Suppressed: |\[CIRCULAR REFERENCE:).*)$/
        # Match Unicode whitespace in the byte-oriented locale.
        blank = !frame && text ~ /^([[:space:]\034-\037]|\341\232\200|\342\200[\200-\206\210-\212\250\251]|\342\201\237|\343\200\200)*$/
        if (frame || (blank && section_bytes) ||
            (!has_exception && text ~ /^([[:alnum:]_$]+[.])+[[:alnum:]_$]+(:.*)?$/)) {
          print_folded(text)
          has_exception = has_exception || !blank
          return
        }
      }

      close_section()
      if (text == "* Exception is:") {
        in_exception = 1
        has_exception = 0
        print_folded(text)
      } else {
        if (text == separator || text == "BUILD FAILED" || index(text, "BUILD FAILED in ") == 1) {
          in_exception = 0
        }
        print line
      }
    }

    {
      if (!index($0, "\r")) {
        print_report_line($0)
        next
      }
      sub(/\r$/, "")
      line_count = split($0, lines, "\r")
      if (!line_count) {
        print_report_line("")
      }
      for (i = 1; i <= line_count; i++) {
        print_report_line(lines[i])
      }
    }

    END { close_section() }
  '
)

run_gradle() (
  local stderr_dir
  stderr_dir=$(mktemp -d) || { ./gradlew "$@"; exit $?; }
  trap 'rm -rf -- "$stderr_dir"' EXIT

  local stderr_pipe="$stderr_dir/stderr"
  local exception_file="$stderr_dir/exception"
  mkfifo "$stderr_pipe" || { ./gradlew "$@"; exit $?; }

  local sgr=$'\033\\[[0-9;]*m'
  local exception_report="/^($sgr)*\\* Exception is:($sgr)*$/,\$"
  # Hold the exception report until Gradle finishes writing stdout.
  sed -Eu "$exception_report{
    w $exception_file
    d
  }" < "$stderr_pipe" >&2 &
  local stderr_pid=$!

  local gradle_status=0
  ./gradlew "$@" 2>"$stderr_pipe" || gradle_status=$?
  wait "$stderr_pid" || :

  if [ -s "$exception_file" ]; then
    if [ "$gradle_status" -eq 0 ]; then
      cat "$exception_file" >&2 || :
    else
      collapse_gradle_stacktraces < "$exception_file" >&2 || cat "$exception_file" >&2 || :
    fi
  fi
  exit "$gradle_status"
)
