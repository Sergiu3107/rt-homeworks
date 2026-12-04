package ssatr.service;

import java.util.Scanner;

/**
 * Consola operatorului: citește comenzi de la tastatură.
 *
 *   show                               afișează dashboard-ul
 *   <deviceId> <COMANDA> [parametru]   trimite o comandă unui device, de exemplu
 *                                      device-1 SET_INTERVAL 1000
 *   help                               afișează comenzile
 *   exit                               oprește serviciul
 */
public class CommandConsole implements Runnable {

    private final MqttConnection mqtt;
    private final Dashboard dashboard;

    public CommandConsole(MqttConnection mqtt, Dashboard dashboard) {
        this.mqtt = mqtt;
        this.dashboard = dashboard;
    }

    @Override
    public void run() {
        Scanner scanner = new Scanner(System.in);
        printHelp();

        while (scanner.hasNextLine()) {
            String line = scanner.nextLine().trim();

            if (line.isEmpty()) {
                continue;
            } else if (line.equals("exit")) {
                break;
            } else if (line.equals("help")) {
                printHelp();
            } else if (line.equals("show")) {
                dashboard.print();
            } else {
                sendCommand(line);
            }
        }
    }

    private void sendCommand(String line) {
        // TODO 6: separați deviceId de restul liniei
        //   ("device-1 SET_INTERVAL 1000" -> "device-1" și "SET_INTERVAL 1000")
        //   și publicați comanda pe Config.commandTopic(deviceId).
        //   Afișați un mesaj de eroare dacă linia nu are formatul corect.
        String[] parts = line.split("\\s+", 2);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            System.out.println("Comanda invalida.");
            return;
        }

        String command = parts[1].trim();
        if (!isValidCommand(command)) {
            System.out.println("Comanda invalida.");
            return;
        }

        mqtt.publish(Config.commandTopic(parts[0]), command);
        System.out.println("Trimis catre " + parts[0] + ": " + command);
    }

    private static boolean isValidCommand(String command) {
        String[] fields = command.split("\\s+", -1);
        if (fields.length == 1) {
            return fields[0].equals("RESET") || fields[0].equals("STATUS");
        }
        if (fields.length != 2) {
            return false;
        }
        if (fields[0].equals("SET_INTERVAL")) {
            try {
                long value = Long.parseLong(fields[1]);
                return value > 0 && value <= Integer.MAX_VALUE;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (fields[0].equals("SET_THRESHOLD")) {
            try {
                double value = Double.parseDouble(fields[1]);
                return Double.isFinite(value);
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    private void printHelp() {
        System.out.println("Comenzi: show | <deviceId> SET_INTERVAL <ms> | <deviceId> SET_THRESHOLD <valoare>");
        System.out.println("         <deviceId> RESET | <deviceId> STATUS | help | exit");
    }
}
