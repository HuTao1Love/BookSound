import { Alert, Box, Button, Card, CardContent, Stack, TextField, Typography } from "@mui/material";
import { useTranslation } from "react-i18next";
import { useState } from "react";
import { api, paths } from "../api/client";
import { Logo } from "../components/Ui";

export default function LoginPage({ setup }: { setup: boolean }) {
  const { t } = useTranslation();
  const [confirmation, setConfirmation] = useState("");
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(new URLSearchParams(location.search).has("error"));

  async function start() {
    setBusy(true);
    try {
      const { url } = await api.post<{ url: string }>(paths.sso, { confirmation });
      window.location.assign(url);
    } catch {
      setBusy(false);
      setFailed(true);
    }
  }

  return (
    <Box
      sx={(th) => ({
        minHeight: "100dvh", display: "grid", placeItems: "center", p: 2,
        background: `radial-gradient(50% 45% at 25% 15%, ${th.palette.gradient.from}26, transparent), radial-gradient(45% 40% at 85% 85%, ${th.palette.gradient.to}1f, transparent)`,
      })}
    >
      <Card sx={{ width: "100%", maxWidth: 420, backdropFilter: "blur(12px)" }}>
        <CardContent sx={{ p: { xs: 3, sm: 4 } }}>
          <Stack spacing={2}>
            <Stack spacing={1.5} sx={{ alignItems: "center", textAlign: "center", pb: 1 }}>
              <Logo size={64} />
              <Typography variant="h5">{t("appName")}</Typography>
              <Typography color="text.secondary">{t("login.tagline")}</Typography>
            </Stack>
            {setup && <TextField type="password" autoComplete="off" label={t("login.confirmation")}
              helperText={t("login.owner")} value={confirmation} onChange={(e) => setConfirmation(e.target.value)} />}
            {failed && <Alert severity="error">{t("login.invalid")}</Alert>}
            <Button variant="contained" size="large" disabled={busy || (setup && !confirmation)} onClick={() => void start()}>{t("login.submit")}</Button>
          </Stack>
        </CardContent>
      </Card>
    </Box>
  );
}
