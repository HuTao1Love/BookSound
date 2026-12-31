import { Alert, Button, Card, CardContent, IconButton, List, ListItem, ListItemText, Stack, Typography } from "@mui/material";
import LogoutIcon from "@mui/icons-material/Logout";
import { useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { useTranslation } from "react-i18next";
import { api, ApiError, paths } from "../api/client";
import { keys, useDevices } from "../api/hooks";
import type { SessionDto } from "../api/types.gen";
import { PageHeader } from "../components/Ui";

export default function AccountPage({ session }: { session: SessionDto }) {
  const { t, i18n } = useTranslation();
  const devices = useDevices();
  const client = useQueryClient();
  const [error, setError] = useState("");
  const when = (ms: number) => new Date(ms).toLocaleString(i18n.language);

  const signOut = async () => {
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

    </Stack>
  );
}
