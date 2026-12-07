# TF Live

App Android para transmitir um **vídeo gravado da galeria** via RTMP/RTMPS
(YouTube, Vimeo, Zoom ou qualquer servidor RTMP).

## Como usar

1. Toque em **Escolher vídeo da galeria**.
2. Escolha o destino: **YouTube**, **Vimeo**, **Zoom** ou **Outro**.
3. Cole a **URL** e a **stream key** (ficam salvas para a próxima vez, uma por plataforma).
4. Escolha a qualidade (Auto já resolve na maioria dos casos).
5. Toque em **INICIAR TRANSMISSÃO**.

A transmissão continua com a tela apagada ou com o app minimizado.
Para parar: botão no app ou **Parar** na notificação.
Quando o vídeo termina, a live é encerrada sozinha (a não ser que o loop esteja ligado).

## O que o app faz por baixo

- Decodifica o vídeo e re-encoda em H.264 + AAC com o encoder de hardware do celular
  (biblioteca [RootEncoder](https://github.com/pedroSG94/RootEncoder)).
- Roda como serviço em primeiro plano, com wake lock e Wi-Fi lock.
- Se a conexão cair, tenta reconectar sozinho por cerca de 2,5 minutos.

## Dicas para lives de 1h30

- Celular na tomada e, de preferência, no Wi-Fi.
- Toque em **Liberar uso em segundo plano** no app (desativa a otimização de bateria).
- Upload da internet: pelo menos o dobro do bitrate escolhido.
- Vídeo ideal: MP4, H.264, 1080p ou 720p, 30 fps.
- O primeiro segundo ou dois podem ficar de fora enquanto conecta: comece o vídeo com uma vinheta ou tela de espera.
- Faça um teste curto antes da live oficial.

### Plataformas

- **YouTube:** URL já preenchida (`rtmp://a.rtmp.youtube.com/live2`); cole a chave do YouTube Studio.
- **Vimeo:** crie o evento usando encoder externo e copie URL RTMPS + stream key do painel Stream.
- **Zoom:** só em Webinar / Zoom Events / Sessions com *Incoming livestream (RTMP)* ativado.
  Reunião comum do Zoom não recebe RTMP.

## Como gerar o APK

### Opção A — GitHub (sem computador)
Suba esta pasta para um repositório no GitHub. O workflow em
`.github/workflows/build-apk.yml` compila o app sozinho a cada envio
e publica o **TF-Live.apk** na página **Releases** do repositório.

### Opção B — Android Studio
1. Abra a pasta `tflive` no Android Studio e espere a sincronização terminar.
2. **Build → Generate App Bundles or APKs → Generate APKs**
   (em versões antigas: **Build → Build Bundle(s) / APK(s) → Build APK(s)**).
3. O arquivo sai em `app/build/outputs/apk/debug/app-debug.apk`.

Todas as versões são assinadas com a mesma chave (guardada em texto em
`app/tflive-debug.keystore.b64`), então uma versão nova instala por cima da anterior.

Se a compilação no GitHub falhar, o próprio workflow abre uma *issue* com o erro.
