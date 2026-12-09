"""Transactional email — Brevo SMTP relay (decisions D10/D12/D15).

Transport choice (Stage A3 card): stdlib ``smtplib`` wrapped in
``asyncio.to_thread`` — no new dependency (``aiosmtplib`` was the listed
alternative). Production points at the Brevo relay
(``smtp-relay.brevo.com:587``, STARTTLS) via the ``SMTP_*`` env vars; the
Unraid template supplies them (Stage A5).

Behaviour:

- SMTP **unconfigured** (empty host/user/pass): the message is logged, not
  sent — dev/test mode, mirroring ScreenTime's mailer behaviour.
- An injected ``sender`` callable replaces the transport entirely, so tests
  never open a socket. Signature: ``(from_addr, to, subject, text) -> None``
  (synchronous; invoked via ``asyncio.to_thread``).
- ``send_alert`` never propagates sender failures (logged instead) — a
  scrape-failure alert must not crash the job that sends it.
"""

import asyncio
import logging
from collections.abc import Callable
from email.message import EmailMessage
from email.utils import formataddr
from smtplib import SMTP

from app.config import Settings

logger = logging.getLogger(__name__)

# (from_addr, to, subject, text) — synchronous, run in a worker thread.
Sender = Callable[[str, str, str, str], None]

_SMTP_TIMEOUT_SECONDS = 30


def _from_address(settings: Settings) -> str:
    if settings.smtp_from and settings.smtp_from_name:
        return formataddr((settings.smtp_from_name, settings.smtp_from))
    return settings.smtp_from or settings.smtp_from_name


def _smtp_send(settings: Settings, from_addr: str, to: str, subject: str, text: str) -> None:
    """Blocking SMTP STARTTLS send (Brevo relay). Runs in a worker thread."""
    message = EmailMessage()
    message["From"] = from_addr
    message["To"] = to
    message["Subject"] = subject
    message.set_content(text)
    with SMTP(settings.smtp_host, settings.smtp_port, timeout=_SMTP_TIMEOUT_SECONDS) as smtp:
        smtp.starttls()
        smtp.login(settings.smtp_user, settings.smtp_pass)
        smtp.send_message(message)


class Mailer:
    """Sends sign-in codes and scrape-failure alerts."""

    def __init__(self, settings: Settings, sender: Sender | None = None):
        self._settings = settings
        self._sender = sender

    @property
    def _configured(self) -> bool:
        s = self._settings
        return bool(s.smtp_host and s.smtp_user and s.smtp_pass)

    async def _dispatch(self, to: str, subject: str, text: str) -> None:
        from_addr = _from_address(self._settings)
        if self._sender is not None:
            await asyncio.to_thread(self._sender, from_addr, to, subject, text)
            return
        if not self._configured:
            logger.info(
                "SMTP unconfigured; logging message instead of sending: "
                "from=%r to=%r subject=%r body=%r",
                from_addr, to, subject, text,
            )
            return
        await asyncio.to_thread(_smtp_send, self._settings, from_addr, to, subject, text)

    async def send_sign_in_code(self, to: str, code: str) -> None:
        """Send an OTP sign-in code (Stage A4 auth will call this)."""
        await self._dispatch(to, "Your Word Games sign-in code", f"Your sign-in code is {code}.")

    async def send_alert(self, to: str, subject: str, text: str) -> None:
        """Send an operational alert (D8/D15). Never raises: sender failures
        are logged so the daily job survives a broken mail relay."""
        try:
            await self._dispatch(to, subject, text)
        except Exception:
            logger.exception("alert email to %r failed (subject=%r)", to, subject)


def create_mailer(settings: Settings, sender: Sender | None = None) -> Mailer:
    """Build a mailer from settings; ``sender`` injects the SMTP boundary."""
    return Mailer(settings, sender=sender)