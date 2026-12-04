// Device-ul IoT din tema 01, de data aceasta pe un ESP32-C3 Super Mini.
//
// Aceeași logică și același protocol ca device-simulator din tema 01, cu trei
// taskuri FreeRTOS în loc de trei thread-uri Java:
//
//   task periodic --(coada de alarme)--> task sporadic
//        |                                     |
//        +---- telemetry ---> MQTT <--- alarm -+
//                              |
//                          commands --> command_received() --(coada de comenzi)--> task aperiodic ---> status
//
// Gata implementate (nu trebuie modificate):
//   config.h         setările: Wi-Fi, broker, STUDENT, valorile inițiale; DEVICE_ID
//                    se citește din adresa MAC a plăcii
//   connection.h/cpp Wi-Fi, ora exactă (SNTP), clientul MQTT, mqtt_publish(), epoch_ms()
//
// Așa cum este, schița se conectează la Wi-Fi și la broker și afișează pe
// Serial comenzile primite. Taskurile le scrieți voi: TODO 0 ... TODO 3.
// Exemplele de pornire sunt în laboratorul 0 din rt-labs-esp32c3; vezi
// exemple/README.md din folderul temei.
//
// Placa: ESP32C3 Dev Module, USB CDC On Boot: Enabled. Serial Monitor: 115200 baud.

#include "config.h"
#include "connection.h"

// Temperatura cipului, în °C, de la senzorul intern al ESP32-C3.
// Este temperatura siliciului, nu a camerei: imediat după pornirea Wi-Fi-ului
// poate fi în jur de 50 °C, apoi scade în câteva minute spre 35-40 °C.
// Rezoluția este de aproximativ 1 °C. Ca să provocați alarme, puneți pragul
// cu SET_THRESHOLD cu un grad sub valoarea citită.
float read_temperature(void) {
    return temperatureRead();
}

// TODO 1: TASK PERIODIC, cu perioada T (inițial PERIOD_MS_INITIAL).
//   Fiecare job:
//   - citește temperatura: read_temperature()
//   - publică telemetria: mqtt_publish("telemetry", "deviceId;timestamp;temperatura")
//     (timestamp = epoch_ms(), tipărit cu %lld; temperatura cu "%.2f")
//   - dacă temperatura depășește pragul (inițial THRESHOLD_INITIAL), pune
//     un eveniment în coada de alarme, fără să se blocheze (timeout 0).
//     Taskul periodic NU tratează alarma: o tratează taskul sporadic.
//   Eliberările respectă grila r_k = r_0 + kT: folosiți așteptare absolută
//   (xTaskDelayUntil), nu relativă (delay, vTaskDelay), ca să nu apară derivă.
//   Perioada și pragul se schimbă prin comenzi (taskul aperiodic), deci sunt
//   variabile globale volatile, citite la fiecare job.
struct AlarmEvent {
    float temperature;
    float threshold;
};

struct CommandEvent {
    char text[COMMAND_MAX_LEN];
};

static QueueHandle_t alarmQueue = NULL;
static QueueHandle_t commandQueue = NULL;

static volatile uint32_t periodMs = PERIOD_MS_INITIAL;
static volatile float threshold = THRESHOLD_INITIAL;

static void periodic_task(void* parameter) {
    (void)parameter;
    TickType_t lastRelease = xTaskGetTickCount();

    for (;;) {
        uint32_t currentPeriod = periodMs;
        xTaskDelayUntil(&lastRelease, pdMS_TO_TICKS(currentPeriod));

        float temperature = read_temperature();
        int64_t timestamp = epoch_ms();
        char message[96];
        snprintf(message, sizeof(message), "%s;%lld;%.2f",
                 DEVICE_ID, (long long)timestamp, temperature);
        Serial.printf("[periodic] job: %s\n", message);
        mqtt_publish("telemetry", message);

        float currentThreshold = threshold;
        if (temperature > currentThreshold) {
            AlarmEvent event = {temperature, currentThreshold};
            if (xQueueSend(alarmQueue, &event, 0) != pdTRUE) {
                Serial.println("[periodic] eveniment de alarmă pierdut: coada este plină");
            }
        }
    }
}

// TODO 2: TASK SPORADIC, tratează alarmele de temperatură.
//   - așteaptă un eveniment din coada de alarme
//   - dacă de la ultima alarmă publicată au trecut mai puțin de
//     MIN_INTERARRIVAL_MS, respinge evenimentul (afișați un mesaj pe Serial)
//   - altfel publică: mqtt_publish("alarm", "deviceId;timestamp;temperatura;prag")
//   Pentru intervale folosiți un timp monoton, millis(), nu epoch_ms().
static void sporadic_task(void* parameter) {
    (void)parameter;
    AlarmEvent event;
    bool hasPublishedAlarm = false;
    uint32_t lastPublishedAt = 0;

    for (;;) {
        if (xQueueReceive(alarmQueue, &event, portMAX_DELAY) == pdTRUE) {
            uint32_t now = millis();
            if (hasPublishedAlarm && now - lastPublishedAt < MIN_INTERARRIVAL_MS) {
                Serial.printf("[sporadic] alarmă respinsă (intervalul minim %lu ms)\n",
                              (unsigned long)MIN_INTERARRIVAL_MS);
                continue;
            }

            char message[96];
            snprintf(message, sizeof(message), "%s;%lld;%.2f;%.2f",
                     DEVICE_ID, (long long)epoch_ms(), event.temperature, event.threshold);
            Serial.printf("[sporadic] alarmă publicată: %s\n", message);
            mqtt_publish("alarm", message);
            hasPublishedAlarm = true;
            lastPublishedAt = now;
        }
    }
}

// TODO 3: TASK APERIODIC, execută comenzile primite de la business service.
//   Comenzile ajung în command_received() (mai jos), care le pune în coada de
//   comenzi; fiecare comandă eliberează un job al taskului:
//     SET_INTERVAL <ms>       schimbă perioada T a taskului periodic
//     SET_THRESHOLD <valoare> schimbă pragul de alarmă
//     RESET                   readuce perioada și pragul la valorile inițiale
//     STATUS                  raportează perioada și pragul curente
//   După fiecare comandă publică o confirmare:
//     mqtt_publish("status", "deviceId;timestamp;OK SET_INTERVAL 1000")
//   O comandă necunoscută sau un parametru invalid nu oprește taskul: se
//   publică "ERROR <motiv>".
static void publish_status(const char* text) {
    char message[128];
    snprintf(message, sizeof(message), "%s;%lld;%s",
             DEVICE_ID, (long long)epoch_ms(), text);
    Serial.printf("[aperiodic] status: %s\n", message);
    mqtt_publish("status", message);
}

static void process_command(const char* text) {
    char command[COMMAND_MAX_LEN];
    strncpy(command, text, sizeof(command));
    command[sizeof(command) - 1] = '\0';

    char* end = command + strlen(command);
    while (end > command && isspace((unsigned char)end[-1])) {
        *--end = '\0';
    }

    char* parameter = command;
    while (*parameter != '\0' && !isspace((unsigned char)*parameter)) {
        parameter++;
    }
    if (*parameter != '\0') {
        *parameter++ = '\0';
        while (*parameter != '\0' && isspace((unsigned char)*parameter)) {
            parameter++;
        }
    }

    if (strcmp(command, "SET_INTERVAL") == 0) {
        char* valueEnd = NULL;
        if (*parameter == '-' || *parameter == '+') {
            publish_status("ERROR interval invalid");
            return;
        }
        unsigned long value = strtoul(parameter, &valueEnd, 10);
        if (*parameter == '\0' || value == 0 || value > UINT32_MAX ||
            valueEnd == parameter || *valueEnd != '\0') {
            publish_status("ERROR interval invalid");
            return;
        }
        periodMs = (uint32_t)value;
        char confirmation[64];
        snprintf(confirmation, sizeof(confirmation), "OK SET_INTERVAL %lu", value);
        publish_status(confirmation);
    } else if (strcmp(command, "SET_THRESHOLD") == 0) {
        char* valueEnd = NULL;
        float value = strtof(parameter, &valueEnd);
        if (*parameter == '\0' || valueEnd == parameter || *valueEnd != '\0' ||
            !isfinite(value)) {
            publish_status("ERROR prag invalid");
            return;
        }
        threshold = value;
        char confirmation[64];
        snprintf(confirmation, sizeof(confirmation), "OK SET_THRESHOLD %.2f", value);
        publish_status(confirmation);
    } else if (strcmp(command, "RESET") == 0) {
        if (*parameter != '\0') {
            publish_status("ERROR RESET nu are parametri");
            return;
        }
        periodMs = PERIOD_MS_INITIAL;
        threshold = THRESHOLD_INITIAL;
        publish_status("OK RESET");
    } else if (strcmp(command, "STATUS") == 0) {
        if (*parameter != '\0') {
            publish_status("ERROR STATUS nu are parametri");
            return;
        }
        char confirmation[64];
        snprintf(confirmation, sizeof(confirmation), "OK STATUS periodMs=%lu threshold=%.2f",
                 (unsigned long)periodMs, (float)threshold);
        publish_status(confirmation);
    } else {
        publish_status("ERROR comanda necunoscuta");
    }
}

static void aperiodic_task(void* parameter) {
    (void)parameter;
    CommandEvent command;

    for (;;) {
        if (xQueueReceive(commandQueue, &command, portMAX_DELAY) == pdTRUE) {
            Serial.printf("[aperiodic] execut comanda: %s\n", command.text);
            process_command(command.text);
        }
    }
}

// Apelată de clientul MQTT pentru fiecare comandă primită (vezi connection.h).
void command_received(const char* text) {
    Serial.printf("[mqtt] comandă primită: %s\n", text);
    // TODO 3: puneți comanda în coada de comenzi, fără să vă blocați
    //   (timeout 0). text este valid doar în timpul acestui apel: elementul
    //   cozii trebuie să conțină textul însuși (de exemplu un struct cu
    //   char text[COMMAND_MAX_LEN]), nu un pointer.
        if (commandQueue == NULL) {
            Serial.println("[mqtt] coada de comenzi nu este inițializată");
            return;
        }

        CommandEvent command;
        strncpy(command.text, text, sizeof(command.text));
        command.text[sizeof(command.text) - 1] = '\0';
        if (xQueueSend(commandQueue, &command, 0) != pdTRUE) {
            Serial.println("[mqtt] comanda a fost respinsă: coada este plină");
        }
}

void setup() {
    Serial.begin(115200);
    // Fără așteptare la scriere: cu placa la USB, dar fără Serial Monitor deschis,
    // fiecare Serial.printf() ar aștepta până la 2 s să fie citit și ar întârzia
    // taskul care scrie. Așa, textul pe care nu-l citește nimeni se pierde.
    Serial.setTxTimeoutMs(0);
    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);  // așteptăm Serial Monitor, cel mult 3 s
    delay(200);
    Serial.println();
    Serial.printf("=== tema 02: STUDENT %s, DEVICE_ID %s ===\n", STUDENT, DEVICE_ID);

    wifi_connect();
    time_sync();

    // TODO 0 (a): creați cele două cozi (xQueueCreate): coada de alarme și
    //   coada de comenzi. Înainte de mqtt_start(): de acolo încolo pot sosi
    //   comenzi, iar command_received() le pune în coada de comenzi.
    alarmQueue = xQueueCreate(10, sizeof(AlarmEvent));
    commandQueue = xQueueCreate(10, sizeof(CommandEvent));
    if (alarmQueue == NULL || commandQueue == NULL) {
        Serial.println("Eroare: cozile FreeRTOS nu au putut fi create");
        while (true) {
            delay(1000);
        }
    }

    mqtt_start();

    // TODO 0 (b): porniți cele trei taskuri (xTaskCreate). După mqtt_start(),
    //   ca primele mesaje publicate să nu se piardă. Alegeți prioritățile
    //   între 2 și 19: peste loopTask (1), sub taskurile sistemului pentru
    //   evenimente și Wi-Fi (20, 23). Stiva, în octeți: cel puțin 4096.
    xTaskCreate(periodic_task, "periodic", 4096, NULL, 5, NULL);
    xTaskCreate(sporadic_task, "sporadic", 4096, NULL, 4, NULL);
    xTaskCreate(aperiodic_task, "aperiodic", 4096, NULL, 3, NULL);
}

void loop() {
    // Totul se face în taskuri: loop() nu are nimic de făcut.
    delay(1000);
}
