package lombok.maven;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

final class CapturingPrintStream extends PrintStream {
    private final ByteArrayOutputStream output;

    private CapturingPrintStream(ByteArrayOutputStream output) {
        super(output);
        this.output = output;
    }

    public String getCapturedOutput() {
        return output.toString();
    }

    static CapturingPrintStream create() {
        return new CapturingPrintStream(new ByteArrayOutputStream());
    }
}
