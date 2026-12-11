#include <LovyanGFX.hpp>
#include <time.h>
#include <math.h>
#include <Wire.h>
#include "ICM20600.h"


// --- Configuração OLED 128x128 com LovyanGFX (4-Wire SPI) ---
#define PIN_SCK 6
#define PIN_DATA 7
#define PIN_CS 5
#define PIN_DC 23
#define PIN_RESET 15
#define SDA_PIN 0
#define SCL_PIN 1
#define motorPin 10
#ifdef RGB_BUILTIN
#define RGB_LED_PIN RGB_BUILTIN
#define buttonPin 11
#else
#define RGB_LED_PIN 8  // GPIO 8 é o pino habitual do LED RGB em várias placas ESP32-C6
#endif
#define SCREEN_WIDTH 128
#define SCREEN_HEIGHT 128

ICM20600 icm20600(true);

class LGFX : public lgfx::LGFX_Device {
  lgfx::Panel_SSD1327 _panel_instance;
  lgfx::Bus_SPI _bus_instance;

public:
  LGFX(void) {
    {  // Configuração do barramento SPI
      auto cfg = _bus_instance.config();

#if defined(CONFIG_IDF_TARGET_ESP32C6)
      cfg.spi_host = SPI2_HOST;
#else
      cfg.spi_host = VSPI_HOST;
#endif
      cfg.spi_mode = 0;
      cfg.freq_write = 10000000;  // 10 MHz (estável para OLED SSD1327)
      cfg.freq_read = 8000000;
      cfg.spi_3wire = false;
      cfg.use_lock = true;
      cfg.dma_channel = SPI_DMA_CH_AUTO;
      cfg.pin_sclk = PIN_SCK;
      cfg.pin_mosi = PIN_DATA;
      cfg.pin_miso = -1;
      cfg.pin_dc = PIN_DC;

      _bus_instance.config(cfg);
      _panel_instance.setBus(&_bus_instance);
    }

    {  // Configuração do painel OLED SSD1327 (128x128, 16 tons de cinzento)
      auto cfg = _panel_instance.config();

      cfg.pin_cs = PIN_CS;
      cfg.pin_rst = PIN_RESET;
      cfg.pin_busy = -1;
      cfg.panel_width = SCREEN_WIDTH;
      cfg.panel_height = SCREEN_HEIGHT;
      cfg.offset_x = 0;
      cfg.offset_y = 0;
      cfg.offset_rotation = 0;
      cfg.dummy_read_pixel = 8;
      cfg.dummy_read_bits = 1;
      cfg.readable = false;
      cfg.invert = false;
      cfg.rgb_order = false;
      cfg.dlen_16bit = false;
      cfg.bus_shared = false;

      _panel_instance.config(cfg);
    }

    setPanel(&_panel_instance);
  }
};

LGFX lcd;
LGFX_Sprite canvas(&lcd);

// --- Hora inicial de arranque (ajusta aqui antes de gravar) ---
const int START_HOUR = 11;    // 0..23
const int START_MINUTE = 30;  // 0..59
const int START_SECOND = 5;   // 0..59

// Centro e raio do mostrador num ecrã quadrado 128x128
const int CX = 64;
const int CY = 64;
const int RADIUS = 60;

static time_t baseEpoch = 0;
static unsigned long baseMillis = 0;
// Helper para definir um dos 16 níveis de cinzento (0 = apagado, 15 = máximo)
uint32_t gray16(uint8_t level) {
  if (level > 15) level = 15;
  uint8_t v = level * 17;  // mapeia 0..15 -> 0..255
  return lcd.color888(v, v, v);
}
int pit = 0;
int rol = 180;
int ultimoEstado = HIGH;
unsigned long ultimoClique = 0;

// ------------------------------------------app setup1
#include <NimBLEDevice.h>
#define DEVICE_NAME "ESP32C6_Notif"
#define SERVICE_UUID "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define CHARACTERISTIC_RX "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"
NimBLEServer* pServer = NULL;
bool deviceConnected = false;
bool oldDeviceConnected = false;
bool numon = false;
class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
    deviceConnected = true;
  }
  void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
    deviceConnected = false;
  }
};
class RxCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* pCharacteristic, NimBLEConnInfo& connInfo) override {
    NimBLEAttValue rxValue = pCharacteristic->getValue();
    if (rxValue.length() > 0) {
      canvas.fillSprite(gray16(0));
      numon = true;
      canvas.setFont(&fonts::Font0);
      canvas.setTextSize(7);
      canvas.setTextColor(gray16(13));
      canvas.setTextDatum(textdatum_t::middle_center);

      char buf[9];
      snprintf(buf, sizeof(buf), rxValue.c_str());
      canvas.drawString(buf, CX, CY);
    }
  }
};


void setInitialClock(int hour, int minute, int second) {
  struct tm t = {};
  t.tm_hour = hour;
  t.tm_min = minute;
  t.tm_sec = second;
  t.tm_isdst = 0;

  baseEpoch = mktime(&t);
  baseMillis = millis();
}

void getInternalTime(int& hours, int& minutes, int& seconds) {
  unsigned long elapsedMs = millis() - baseMillis;
  time_t currentEpoch = baseEpoch + (time_t)(elapsedMs / 1000UL);

  struct tm currentTm;
  localtime_r(&currentEpoch, &currentTm);

  hours = currentTm.tm_hour;
  minutes = currentTm.tm_min;
  seconds = currentTm.tm_sec;
}

void drawHand(int cx, int cy, float angleDeg, int length, uint8_t grayLevel) {
  float rad = (angleDeg - 90.0f) * DEG_TO_RAD;
  int x2 = cx + (int)roundf(cosf(rad) * length);
  int y2 = cy + (int)roundf(sinf(rad) * length);
  canvas.drawCircle(x2, y2, 3, gray16(grayLevel));
}

void drawClockFace() {
  // Aro exterior em tom intermédio (nível 8 de 15)
  canvas.drawCircle(CX, CY, RADIUS, gray16(8));

  // 12 marcas das horas (quartos mais brilhantes: nível 14; restantes: nível 6)
  for (int i = 0; i < 12; i++) {
    float angleDeg = i * 30.0f;
    float rad = (angleDeg - 90.0f) * DEG_TO_RAD;

    int outerR = (i % 3 == 0) ? (RADIUS) : (RADIUS - 3);
    int innerR = (i % 3 == 0) ? (RADIUS - 12) : (RADIUS - 8);

    int x1 = CX + (int)roundf(cosf(rad) * innerR);
    int y1 = CY + (int)roundf(sinf(rad) * innerR);
    int x2 = CX + (int)roundf(cosf(rad) * outerR);
    int y2 = CY + (int)roundf(sinf(rad) * outerR);

    uint8_t tickGray = (i % 3 == 0) ? 14 : 6;
    canvas.drawLine(x1, y1, x2, y2, gray16(tickGray));
  }
}

void drawAnalogClock(int hours, int minutes, int seconds) {
  lcd.wakeup();
  canvas.pushSprite(0, 0);
  if (seconds == 0)
    canvas.fillSprite(gray16(0));
  drawClockFace();

  int h12 = hours % 12;
  for (int i = 0; i < seconds; i++) {
    float secAngle = i * 6.0f;
    // Ponteiro dos segundos (nível 5 - cinzento discreto)
    drawHand(CX, CY, secAngle, RADIUS - 12, 15);
  }
  float minAngle = minutes * 6.0f;
  float hourAngle = (h12 + minutes / 60.0f) * 30.0f;

  // Ponteiro das horas (nível 15 - brilho máximo)
  drawHand(CX, CY, hourAngle, RADIUS - 32, 6);
  // Ponteiro dos minutos (nível 11 - cinzento claro)
  drawHand(CX, CY, minAngle, RADIUS - 22, 8);


  canvas.pushSprite(0, 0);
}
void drawDigitalClock(int hours, int minutes, int seconds) {
  canvas.fillRect(40, 60, 47, 7, gray16(0));
  canvas.setFont(&fonts::Font0);
  canvas.setTextSize(1);
  canvas.setTextColor(gray16(13));
  canvas.setTextDatum(textdatum_t::middle_center);

  char buf[9];
  snprintf(buf, sizeof(buf), "%02d:%02d:%02d", hours, minutes, seconds);
  canvas.drawString(buf, CX, CY);

  canvas.pushSprite(0, 0);
}

void setup() {
  lcd.init();
  lcd.setRotation(0);
  lcd.setBrightness(255);  // Contraste/brilho geral (0..255)
  Wire.begin(SDA_PIN, SCL_PIN);
  rgbLedWrite(RGB_LED_PIN, 0, 0, 0);
  canvas.setColorDepth(8);
  canvas.createSprite(SCREEN_WIDTH, SCREEN_HEIGHT);

  setInitialClock(START_HOUR, START_MINUTE, START_SECOND);
  icm20600.initialize();

  pinMode(motorPin, OUTPUT);
  digitalWrite(motorPin, LOW);
  pinMode(buttonPin, INPUT_PULLUP);
  // ------------------app 2

  NimBLEDevice::init(DEVICE_NAME);
  pServer = NimBLEDevice::createServer();
  pServer->setCallbacks(new ServerCallbacks());

  NimBLEService* pService = pServer->createService(SERVICE_UUID);
  NimBLECharacteristic* pRxCharacteristic = pService->createCharacteristic(
    CHARACTERISTIC_RX,
    NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  pRxCharacteristic->setCallbacks(new RxCallbacks());

  pService->start();

  NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
  pAdvertising->addServiceUUID(SERVICE_UUID);
  pAdvertising->enableScanResponse(true);
  pAdvertising->setName(DEVICE_NAME);  // <-- OBRIGATÓRIO na NimBLE v2.x!
  pAdvertising->start();
}

void loop() {
  float accX = icm20600.getAccelerationX();
  float accY = icm20600.getAccelerationY();
  float accZ = icm20600.getAccelerationZ();
  static int lastSecond = -1;
  int h, m, s;
  getInternalTime(h, m, s);
  unsigned long agora = millis();
  int estadoAtual = digitalRead(buttonPin);
  //------------------- app 3

  if (!deviceConnected && oldDeviceConnected) {
    NimBLEDevice::startAdvertising();
    oldDeviceConnected = deviceConnected;
  }
  if (deviceConnected && !oldDeviceConnected) {
    oldDeviceConnected = deviceConnected;
  }

  float roll = atan2(accY, accZ) * 180.0 / PI;
  float pitch = atan2(-accX, sqrt(accY * accY + accZ * accZ)) * 180.0 / PI;

  if (ultimoEstado == HIGH && estadoAtual == LOW && (agora - ultimoClique > 200)) {
    ultimoClique = agora;
    pit=pitch;
    rol=roll;
    
  }
  ultimoEstado = estadoAtual;

  if (numon == true) {
    lcd.wakeup();
    canvas.pushSprite(0, 0);
    digitalWrite(motorPin, HIGH);
    delay(2000);
    digitalWrite(motorPin, LOW);
    delay(3000);
    numon = false;
    canvas.fillSprite(gray16(0));
    canvas.pushSprite(0, 0);
  } else {
    if ((pitch < pit + 40 && pitch > pit - 40) && (rol>0 && ((roll > -rol - 40 && roll < -rol + 40) or (roll > rol - 40 && roll < rol + 40)))or(rol<0 && ((roll > rol - 40 && roll < rol + 40) or (roll > -rol - 40 && roll < -rol + 40)))) {
      if (s != lastSecond) {
        lastSecond = s;
        drawAnalogClock(h, m, s);
        drawDigitalClock(h, m, s);
      }
    } else {
      canvas.fillSprite(0);
      lcd.sleep();
    }
  }
  delay(50);
}