#include <esp_now.h>
#include <WiFi.h>

const int pinoBotao = 26; // Botão ligado ao GPIO 26 do ESP32E

// SUBSTITUI PELO ENDEREÇO MAC DO TEU ESP32-C6 (ex: 24:EC:4A:12:34:56 -> {0x24, 0xEC, 0x4A, 0x12, 0x34, 0x56})
uint8_t macRecetorC6[] = {0xAC, 0xEB, 0xE6, 0x0D, 0x4E, 0x28};

typedef struct struct_mensagem {
  bool vibrar;
} struct_mensagem;

struct_mensagem dadosEnviar;

int estadoBotaoEstavel = HIGH;
int ultimoEstadoBotao = HIGH;
unsigned long ultimoDebounce = 0;
const unsigned long atrasoDebounce = 50UL;

esp_now_peer_info_t peerInfo;

void setup() {
  Serial.begin(115200);

  pinMode(pinoBotao, INPUT_PULLUP);
  WiFi.mode(WIFI_STA);

  if (esp_now_init() != ESP_OK) {
    Serial.println("Erro ao iniciar ESP-NOW");
    return;
  }

  memcpy(peerInfo.peer_addr, macRecetorC6, 6);
  peerInfo.channel = 0;  
  peerInfo.encrypt = false;

  if (esp_now_add_peer(&peerInfo) != ESP_OK) {
    Serial.println("Falha ao registar o ESP32-C6");
    return;
  }

  Serial.println("ESP32E (Emissor) pronto! Pressiona o botao.");
}

void loop() {
  unsigned long agora = millis();
  int leituraAtual = digitalRead(pinoBotao);

  if (leituraAtual != ultimoEstadoBotao) {
    ultimoDebounce = agora;
  }

  if ((agora - ultimoDebounce) >= atrasoDebounce) {
    if (leituraAtual != estadoBotaoEstavel) {
      estadoBotaoEstavel = leituraAtual;

      if (estadoBotaoEstavel == LOW) {
        Serial.println("Botao pressionado! A enviar sinal para o ESP32-C6...");
        dadosEnviar.vibrar = true;
        esp_now_send(macRecetorC6, (uint8_t *) &dadosEnviar, sizeof(dadosEnviar));
      }
    }
  }
  ultimoEstadoBotao = leituraAtual;
}