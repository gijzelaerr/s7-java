package io.github.gijzelaerr.s7;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The client against python-snap7's server emulator, which {@code integration/run.py} starts and names in
 * {@code S7_EMULATOR}; skipped without it.
 */
@EnabledIfEnvironmentVariable(named = "S7_EMULATOR", matches = ".+")
class EmulatorTest extends EmulatorTests {

    @Override
    String address() {
        return System.getenv("S7_EMULATOR");
    }
}
