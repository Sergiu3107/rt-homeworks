package ssatr.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.eclipse.paho.client.mqttv3.MqttException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BusinessServiceLogicTest {

    @TempDir
    Path tempDirectory;

    @Test
    void dashboardRetainsLatestTemperatureAndCountsAlarms() {
        Dashboard dashboard = new Dashboard();
        long now = System.currentTimeMillis();
        dashboard.updateTelemetry("esp32-a1b2c3", now - 1000, 36.45);
        dashboard.updateAlarm("esp32-a1b2c3", now);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(output));
            dashboard.print();
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString();
        assertTrue(rendered.contains("esp32-a1b2c3"));
        assertTrue(rendered.contains("36.45"));
        assertTrue(rendered.contains("1"));
    }

    @Test
    void messageProcessorStoresRawMessagesAndSurvivesMalformedInput() throws Exception {
        BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
        CsvStorage storage = new CsvStorage(tempDirectory.toString());
        MessageProcessor processor = new MessageProcessor("telemetry", inbox, storage, new Dashboard());
        Thread worker = new Thread(processor);
        Path csv = tempDirectory.resolve("telemetry.csv");
        String first = "esp32-a1b2c3;1700000000000;36.45";
        String malformed = "not-a-valid-message";
        String second = "esp32-b2c3d4;1700000000001;37.50";

        worker.start();
        try {
            inbox.add(first);
            inbox.add(malformed);
            inbox.add(second);

            List<String> rows = awaitRows(csv, 4);
            assertEquals("deviceId;timestamp;temperatura", rows.get(0));
            assertEquals(first, rows.get(1));
            assertEquals(malformed, rows.get(2));
            assertEquals(second, rows.get(3));
        } finally {
            worker.interrupt();
            worker.join(2000);
        }
        assertFalse(worker.isAlive(), "message processor did not stop after interruption");
    }

    @Test
    void commandConsolePublishesValidCommandsAndRejectsInvalidLines() throws Exception {
        RecordingMqtt mqtt = new RecordingMqtt();
        ByteArrayInputStream input = new ByteArrayInputStream(
                ("esp32-a1b2c3 SET_INTERVAL 1000\n"
                        + "esp32-a1b2c3 SET_THRESHOLD 29.5\n"
                        + "esp32-a1b2c3 RESET\n"
                        + "esp32-a1b2c3 STATUS\n"
                        + "esp32-a1b2c3 UNKNOWN value\n"
                        + "invalid\n"
                        + "exit\n").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        java.io.InputStream originalIn = System.in;
        try {
            System.setIn(input);
            System.setOut(new PrintStream(output));
            new CommandConsole(mqtt, new Dashboard()).run();
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
        }

        PublishedMessage sent = mqtt.messages.poll(1, TimeUnit.SECONDS);
        assertNotNull(sent);
        assertEquals(Config.commandTopic("esp32-a1b2c3"), sent.topic());
        assertEquals("SET_INTERVAL 1000", sent.payload());
        PublishedMessage threshold = mqtt.messages.poll(1, TimeUnit.SECONDS);
        assertNotNull(threshold);
        assertEquals("SET_THRESHOLD 29.5", threshold.payload());
        PublishedMessage reset = mqtt.messages.poll(1, TimeUnit.SECONDS);
        assertNotNull(reset);
        assertEquals("RESET", reset.payload());
        PublishedMessage status = mqtt.messages.poll(1, TimeUnit.SECONDS);
        assertNotNull(status);
        assertEquals("STATUS", status.payload());
        assertTrue(mqtt.messages.isEmpty());
        assertTrue(output.toString().contains("Comanda invalida."));
    }

    private static List<String> awaitRows(Path csv, int expectedRows) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (Files.exists(csv)) {
                List<String> rows = Files.readAllLines(csv);
                if (rows.size() >= expectedRows) {
                    return rows;
                }
            }
            Thread.sleep(10);
        }
        assertTrue(Files.exists(csv), "CSV was not created");
        List<String> rows = Files.readAllLines(csv);
        assertTrue(rows.size() >= expectedRows, "processor did not write all messages");
        return rows;
    }

    private record PublishedMessage(String topic, String payload) {
    }

    private static final class RecordingMqtt extends MqttConnection {
        private final BlockingQueue<PublishedMessage> messages = new LinkedBlockingQueue<>();

        private RecordingMqtt() throws MqttException {
            super("unit-test");
        }

        @Override
        public void publish(String topic, String text) {
            messages.add(new PublishedMessage(topic, text));
        }
    }
}
