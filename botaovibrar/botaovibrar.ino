const int motorPin =4;    // Pino da base do 2N2222
const int buttonPin = 7;   // Pino do botão (GPIO 6)

bool aVibrar = false;
unsigned long inicioVibracao = 0;
const unsigned long duracaoVibracao = 2000; // 2 segundos

int ultimoEstado = HIGH;
unsigned long ultimoClique = 0;

void setup() {
  Serial.begin(115200);
  delay(1000);
  pinMode(motorPin, OUTPUT);
  pinMode(buttonPin, INPUT_PULLUP);
  digitalWrite(motorPin, LOW);
   Serial.println("comecou");
}

void loop() {
  unsigned long agora = millis();
  int estadoAtual = digitalRead(buttonPin);

  // Reage imediatamente ao toque (HIGH -> LOW) e ignora ruído nos 200ms seguintes
  if (ultimoEstado == HIGH && estadoAtual == LOW && (agora - ultimoClique > 200)) {
    ultimoClique = agora;
    aVibrar = true;
    inicioVibracao = agora;
    digitalWrite(motorPin, HIGH);
    Serial.println("Botao premido -> Motor ON (2s)");
  }
  ultimoEstado = estadoAtual;

  // Desliga o motor após 2 segundos sem bloquear o ESP32-C6
  if (aVibrar && (agora - inicioVibracao >= duracaoVibracao)) {
    aVibrar = false;
    digitalWrite(motorPin, LOW);
    Serial.println("2s concluidos -> Motor OFF");
  }
}