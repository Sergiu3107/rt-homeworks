package ssatr.exemple.mqtt;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;

class MqttSubscriberExampleTest {

    @Test
    void printingCallbackDisplaysReceivedTopicAndPayload() {
        MqttSubscriberExample.PrintingCallback callback = new MqttSubscriberExample.PrintingCallback();
        MqttMessage message = new MqttMessage("Salut #1".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;

        try {
            System.setOut(new PrintStream(output));
            callback.messageArrived("ssatr/student/exemplu/salut", message);
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString();
        assertTrue(rendered.contains("ssatr/student/exemplu/salut"));
        assertTrue(rendered.contains("Salut #1"));
    }
}
