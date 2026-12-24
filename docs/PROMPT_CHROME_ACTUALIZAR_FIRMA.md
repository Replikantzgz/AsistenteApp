# Prompt para la extensión de Claude en Chrome: actualizar la huella de firma

Pégalo tal cual en la extensión de Claude en Chrome, con la sesión de Google de Santi Valero abierta.

```
Abre https://console.cloud.google.com y comprueba arriba a la derecha que la sesión es la de Santi Valero (si no, cambia de cuenta). Selecciona el proyecto de la app Alfred.

Ve a APIs y servicios → Credenciales. En "ID de cliente de OAuth 2.0" abre el cliente de tipo Android cuyo nombre de paquete es com.iatualcance.alfred.

Cambia la "Huella digital del certificado SHA-1" por esta (sustituye la anterior):
F9:31:49:D4:AB:39:B4:10:B5:90:B6:96:DD:98:3C:20:17:88:63:FF

Guarda. Si Google avisa de que el cambio puede tardar unos minutos en aplicarse, es normal.

Cuando termine, dime qué cliente has modificado y qué huella queda guardada.
```

Nota: la huella nueva corresponde a la clave de firma creada el 2026-12-24. Se usa también en .github/workflows/build-apk.yml (EXPECTED_SHA1).
