#include <esp_now.h>
#include <WiFi.h>

const int pinoMotor = 4; // Motor ligado ao GPIO 4 do ESP32-C6

typedef struct struct_mensagem {
  bool vibrar;
} struct_mensagem;

struct_mensagem dadosReceber;

bool aVibrar = false;
unsigned long inicioVibracao = 0;
const unsigned long duracaoVibracao = 2000UL; // 2 segundos

// Executado automaticamente quando recebe sinal do ESP32E
void OnDataRecv(const esp_now_recv_info_t * info, const uint8_t *incomingData, int len) {
  memcpy(&dadosReceber, incomingData, sizeof(dadosReceber));
  if (dadosReceber.vibrar) {
    aVibrar = true;
    inicioVibracao = millis();
    digitalWrite(pinoMotor, HIGH);
    Serial.println("Sinal recebido do ESP32E! Motor ligado por 2 segundos...");
  }
}

void setup() {
  Serial.begin(115200);
  delay(1500);

  pinMode(pinoMotor, OUTPUT);
  digitalWrite(pinoMotor, LOW);

  WiFi.mode(WIFI_STA);

  if (esp_now_init() != ESP_OK) {
    Serial.println("Erro ao iniciar ESP-NOW");
    return;
  }

  esp_now_register_recv_cb(OnDataRecv);
  Serial.println("ESP32-C6 (Recetor) pronto a aguardar sinal!");
}

void loop() {
  // Desliga o motor exatamente 2 segundos depois sem bloquear o processador
  if (aVibrar && (millis() - inicioVibracao >= duracaoVibracao)) {
    aVibrar = false;
    digitalWrite(pinoMotor, LOW);
    Serial.println("Vibracao terminada.");
  }
}