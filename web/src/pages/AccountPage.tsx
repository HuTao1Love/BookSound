import { Alert, Button, Card, CardContent, IconButton, List, ListItem, ListItemText, Stack, TextField, Typography } from "@mui/material";
import LogoutIcon from "@mui/icons-material/Logout";
import { useQueryClient } from "@tanstack/react-query";
import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { api, ApiError, paths } from "../api/client";
import { keys, useDevices } from "../api/hooks";
import type { SessionDto } from "../api/types.gen";
import { PageHeader } from "../components/Ui";

export default function AccountPage({ session }: { session: SessionDto }) {
  const { t, i18n } = useTranslation();
  const devices = useDevices();
  const client = useQueryClient();
  const [code, setCode] = useState("");
  const [error, setError] = useState("");
  useEffect(() => {
    if (!code) return;
    const timeout = window.setTimeout(() => setCode(""), 300_000);
    return () => window.clearTimeout(timeout);
  }, [code]);
  const when = (ms: number) => new Date(ms).toLocaleString(i18n.language);

  const signOut = async () => {
    setCode("");
    try {
      await api.post(paths.logout);
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 401)) {
        setError(t("account.logoutFailed"));
        return;
      }
    }
    client.setQueryData(keys.me, null);
    window.location.href = "/login";
  };

  return (
    <Stack spacing={3}>
      <PageHeader
        title={session.user.name}
        subtitle={session.user.isAdmin ? t("account.admin") : t("account.user")}
        actions={<Button variant="outlined" startIcon={<LogoutIcon />} onClick={() => void signOut()}>{t("account.signOut")}</Button>}
      />

      {error && <Alert severity="error">{error}</Alert>}
      <Card variant="outlined">
        <CardContent>
          <Typography variant="h6">{t("account.devices")}</Typography>
          <List>
            {devices.data?.map((d) => (
              <ListItem key={d.id} disableGutters secondaryAction={!d.current && (
                <IconButton edge="end" aria-label={t("account.revoke")} onClick={async () => {
                  await api.delete(`${paths.devices}/${d.id}`);
                  void client.invalidateQueries({ queryKey: keys.devices });
                }}><LogoutIcon /></IconButton>
              )}>
                <ListItemText
                  primary={`${d.name}${d.current ? ` (${t("account.thisDevice")})` : ""}`}
                  secondary={`${t(`account.kind.${d.kind}`)} · ${t("account.lastSeen", { when: when(d.lastSeenAt ?? d.createdAt) })}`}
                />
              </ListItem>
            ))}
          </List>
        </CardContent>
      </Card>

      <Card variant="outlined">
        <CardContent>
          <Stack spacing={1.5} sx={{ maxWidth: 360 }}>
            <Typography variant="h6">{t("account.pair")}</Typography>
            <Typography color="text.secondary">{t("account.pairHint")}</Typography>
            {code && <TextField value={code} slotProps={{ input: { readOnly: true } }} onFocus={(e) => e.target.select()} />}
            <Button variant="contained" onClick={async () => {
              setError("");
              setCode("");
              try {
                setCode((await api.post<{ code: string }>(paths.pairCode)).code);
              } catch (e) {
                setError(e instanceof Error ? e.message : String(e));
              }
            }}>{t("account.generateCode")}</Button>
          </Stack>
        </CardContent>
      </Card>
    </Stack>
  );
}
