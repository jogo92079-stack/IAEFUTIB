# Legend AI Assistant


App Android nativo (Kotlin, sem dependências externas, sem root) que lê o radar do jogo via
MediaProjection, decide a jogada no `TacticalRadarEngine` (HSV) e executa toques via AccessibilityService.

## Build
- Local: `gradle assembleDebug` (Gradle 8.7, JDK 17, Android SDK 34).
- GitHub: suba o projeto; o workflow `.github/workflows/build.yml` gera o APK em *Actions > Artifacts*.

## Uso
1. Abra o app (paisagem) e conclua os passos 1 a 3 (sobreposição, serviço de toque, captura).
2. Passo 4 abre o HUD. Abra o jogo.
3. HUD > **Calibrar**: encaixe o retângulo vermelho no radar, arraste cada círculo sobre o botão
   correspondente (ANALÓGICO, PASSE, PROFUNDIDADE, CHUTE, CORRER/PRESSÃO, PIXEL_POSSE_BOLA —
   este último sobre um ponto da UI que muda de brilho quando você tem a bola).
   Use **Cor: Meu Time** / **Cor: Adversário** e toque sobre um ícone no radar. **Salvar**.
4. Confira o Raio-X (`Bola: OK | Aliados | Rivais`). Com os números corretos, toque **▶ IA**.
5. No 2º tempo use **⇄ Lado**.

## Observações
- Mantenha o HUD fora da área do radar (a captura enxerga as janelas de overlay).
- A calibração é salva por resolução/orientação de tela.
- Se o uniforme do time for branco, a detecção da bola (alta luminância) pode conflitar.
