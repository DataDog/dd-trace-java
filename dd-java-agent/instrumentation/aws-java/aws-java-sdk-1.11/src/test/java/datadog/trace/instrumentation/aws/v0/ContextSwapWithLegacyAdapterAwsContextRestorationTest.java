package datadog.trace.instrumentation.aws.v0;

import datadog.trace.test.junit.utils.context.LegacyContextTestingExtension;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Exercises swap-based AWS advice through the legacy context-manager adapter.
 */
@ExtendWith(LegacyContextTestingExtension.class)
class ContextSwapWithLegacyAdapterAwsContextRestorationTest
    extends ContextSwapAwsContextRestorationTest
{
}
