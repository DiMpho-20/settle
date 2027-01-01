package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the bank remembers across a crash: one JSON line per instruction received or sent and per
 * outcome decided or learned, forced to disk before the bank acts on it. Without a configured file nothing is kept,
 * and a restart forgets everything.
 */
@Component
class BankJournal implements DisposableBean {

    /** Exactly one field is set. */
    record Line(CreditTransferInstruction received, PaymentStatusReport decided, CreditTransferInstruction sent,
                OutgoingPayment.Outcome learned) {}

    private static final Logger log = LoggerFactory.getLogger(BankJournal.class);

    private final JsonMapper json;
    private final List<Line> recovered = new ArrayList<>();
    private final FileChannel channel;

    boolean isKept() {
        return channel != null;
    }

    BankJournal(SimulatorProperties properties, JsonMapper json) {
        this.json = json;
        this.channel = properties.journal() == null ? null : open(properties.journal());
    }

    /** The lines that were already in the file at start-up, oldest first. */
    List<Line> recovered() {
        return recovered;
    }

    void received(CreditTransferInstruction instruction) {
        append(new Line(instruction, null, null, null));
    }

    void decided(PaymentStatusReport report) {
        append(new Line(null, report, null, null));
    }

    void sent(CreditTransferInstruction instruction) {
        append(new Line(null, null, instruction, null));
    }

    void learned(OutgoingPayment.Outcome outcome) {
        append(new Line(null, null, null, outcome));
    }

    private synchronized void append(Line line) {
        if (channel == null) {
            return;
        }
        try {
            ByteBuffer bytes = ByteBuffer.wrap((json.writeValueAsString(line) + "\n").getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private FileChannel open(Path file) {
        try {
            FileChannel opened = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            byte[] content = Files.readAllBytes(file);
            // A crash can cut the last line short. It was never acted on, so drop it.
            int complete = content.length;
            while (complete > 0 && content[complete - 1] != '\n') {
                complete--;
            }
            for (String line : new String(content, 0, complete, StandardCharsets.UTF_8).lines().toList()) {
                recovered.add(json.readValue(line, Line.class));
            }
            opened.truncate(complete);
            opened.position(complete);
            log.info("Recovered {} journal lines from {}", recovered.size(), file);
            return opened;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (JacksonException e) {
            throw new IllegalStateException("corrupt journal " + file, e);
        }
    }

    @Override
    public void destroy() throws IOException {
        if (channel != null) {
            channel.close();
        }
    }
}
