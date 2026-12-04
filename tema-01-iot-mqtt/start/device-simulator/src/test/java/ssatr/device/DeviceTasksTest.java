package ssatr.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.paho.client.mqttv3.MqttException;
import org.junit.jupiter.api.Test;

class DeviceTasksTest {

    @Test
    void periodicTaskPublishesTelemetryAndQueuesThresholdEvents() throws Exception {
        RecordingMqtt mqtt = new RecordingMqtt();
        BlockingQueue<AlarmEvent> alarmEvents = new LinkedBlockingQueue<>();
        PeriodicTelemetryTask task = new PeriodicTelemetryTask(
                "device-test", new FixedTemperatureSensor(30.25), mqtt, alarmEvents);
        task.setPeriodMs(20);
        task.setThreshold(28.0);

        Thread worker = new Thread(task);
        worker.start();
        try {
            PublishedMessage message = mqtt.messages.poll(2, TimeUnit.SECONDS);
            assertNotNull(message, "periodic telemetry was not published");
            assertEquals(Config.telemetryTopic("device-test"), message.topic());

            String[] fields = message.payload().split(";");
            assertEquals(3, fields.length);
            assertEquals("device-test", fields[0]);
            assertTrue(Long.parseLong(fields[1]) > 0);
            assertEquals("30.25", fields[2]);

            AlarmEvent alarm = alarmEvents.poll(2, TimeUnit.SECONDS);
            assertNotNull(alarm, "threshold crossing was not queued");
            assertEquals(30.25, alarm.temperature());
            assertEquals(28.0, alarm.threshold());
        } finally {
            worker.interrupt();
            worker.join(2000);
        }
        assertTrue(!worker.isAlive(), "periodic task did not stop after interruption");
    }

    @Test
    void sporadicTaskRejectsEventsInsideMinimumInterarrivalAndPublishesLaterEvents() throws Exception {
        RecordingMqtt mqtt = new RecordingMqtt();
        BlockingQueue<AlarmEvent> alarmEvents = new LinkedBlockingQueue<>();
        long firstArrival = System.nanoTime();
        long minimum = TimeUnit.MILLISECONDS.toNanos(SporadicAlarmTask.MIN_INTERARRIVAL_MS);
        alarmEvents.add(new AlarmEvent(31.0, 28.0, firstArrival));
        alarmEvents.add(new AlarmEvent(32.0, 28.0, firstArrival + minimum - 1));
        alarmEvents.add(new AlarmEvent(33.0, 28.0, firstArrival + minimum));

        Thread worker = new Thread(new SporadicAlarmTask("device-test", mqtt, alarmEvents));
        worker.start();
        try {
            PublishedMessage first = mqtt.messages.poll(2, TimeUnit.SECONDS);
            PublishedMessage second = mqtt.messages.poll(2, TimeUnit.SECONDS);
            assertNotNull(first, "first alarm was not published");
            assertNotNull(second, "alarm after the minimum interval was not published");
            assertTrue(mqtt.messages.isEmpty(), "an event inside the minimum interval was published");
            assertEquals(Config.alarmTopic("device-test"), first.topic());
            assertEquals(Config.alarmTopic("device-test"), second.topic());
            assertEquals("31.00", first.payload().split(";")[2]);
            assertEquals("33.00", second.payload().split(";")[2]);
        } finally {
            worker.interrupt();
            worker.join(2000);
        }
        assertTrue(!worker.isAlive(), "sporadic task did not stop after interruption");
    }

    @Test
    void aperiodicTaskAppliesCommandsAndContinuesAfterInvalidInput() throws Exception {
        RecordingMqtt mqtt = new RecordingMqtt();
        FixedTemperatureSensor sensor = new FixedTemperatureSensor(22.0);
        BlockingQueue<String> commands = new LinkedBlockingQueue<>();
        PeriodicTelemetryTask periodic = new PeriodicTelemetryTask(
                "device-test", sensor, mqtt, new LinkedBlockingQueue<>());
        commands.add("SET_INTERVAL 750");
        commands.add("SET_THRESHOLD 29.5");
        commands.add("STATUS");
        commands.add("SET_INTERVAL 0");
        commands.add("RESET");
        commands.add("NOT_A_COMMAND");

        Thread worker = new Thread(
                new AperiodicCommandTask("device-test", sensor, mqtt, commands, periodic));
        worker.start();
        try {
            PublishedMessage[] responses = new PublishedMessage[6];
            for (int i = 0; i < responses.length; i++) {
                responses[i] = mqtt.messages.poll(2, TimeUnit.SECONDS);
                assertNotNull(responses[i], "command response " + i + " was not published");
                assertEquals(Config.statusTopic("device-test"), responses[i].topic());
            }

            assertEquals(750, periodic.getPeriodMs());
            assertEquals(29.5, periodic.getThreshold());
            assertEquals(1, sensor.resetCount.get());
            assertTrue(responses[0].payload().endsWith("OK SET_INTERVAL 750"));
            assertTrue(responses[1].payload().endsWith("OK SET_THRESHOLD 29.50"));
            assertTrue(responses[2].payload().endsWith("OK STATUS periodMs=750 threshold=29.50"));
            assertTrue(responses[3].payload().contains("ERROR"));
            assertTrue(responses[4].payload().endsWith("OK RESET"));
            assertTrue(responses[5].payload().contains("ERROR"));
        } finally {
            worker.interrupt();
            worker.join(2000);
        }
        assertTrue(!worker.isAlive(), "aperiodic task did not stop after interruption");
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

    private static final class FixedTemperatureSensor extends TemperatureSensor {
        private final double temperature;
        private final AtomicInteger resetCount = new AtomicInteger();

        private FixedTemperatureSensor(double temperature) {
            this.temperature = temperature;
        }

        @Override
        public synchronized double read() {
            return temperature;
        }

        @Override
        public synchronized void reset() {
            resetCount.incrementAndGet();
        }
    }
}
