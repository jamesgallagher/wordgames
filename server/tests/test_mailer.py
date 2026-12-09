"""Mailer tests: the SMTP boundary is injected (``sender``) — no sockets, no network."""

import logging

from app.mailer import create_mailer


class RecordingSender:
    """Fake SMTP boundary: records (from_addr, to, subject, text) messages."""

    def __init__(self):
        self.messages: list[tuple[str, str, str, str]] = []

    def __call__(self, from_addr, to, subject, text):
        self.messages.append((from_addr, to, subject, text))


async def test_send_sign_in_code_records_from_to_subject_body(make_settings):
    sender = RecordingSender()
    mailer = create_mailer(
        make_settings(
            smtp_host="smtp-relay.brevo.com",
            smtp_user="user",
            smtp_pass="pass",
            smtp_from="wordgames@example.com",
            smtp_from_name="Word Games",
        ),
        sender=sender,
    )

    await mailer.send_sign_in_code("admin@example.com", "123456")

    assert len(sender.messages) == 1
    from_addr, to, subject, text = sender.messages[0]
    assert from_addr == "Word Games <wordgames@example.com>"
    assert to == "admin@example.com"
    assert subject == "Your Word Games sign-in code"
    assert "123456" in text


async def test_send_alert_records_from_to_subject_body(make_settings):
    sender = RecordingSender()
    mailer = create_mailer(
        make_settings(
            smtp_host="smtp-relay.brevo.com",
            smtp_user="user",
            smtp_pass="pass",
            smtp_from="wordgames@example.com",
            smtp_from_name="Word Games",
        ),
        sender=sender,
    )

    await mailer.send_alert("admin@example.com", "Scrape failed", "details here")

    assert len(sender.messages) == 1
    from_addr, to, subject, text = sender.messages[0]
    assert from_addr == "Word Games <wordgames@example.com>"
    assert to == "admin@example.com"
    assert subject == "Scrape failed"
    assert text == "details here"


async def test_unconfigured_smtp_logs_instead_of_sending(make_settings, caplog):
    """Empty host/user/pass → dev/test mode: log the message, send nothing."""
    mailer = create_mailer(make_settings())  # SMTP fields empty, no sender

    with caplog.at_level(logging.INFO, logger="app.mailer"):
        await mailer.send_alert("admin@example.com", "Scrape failed", "details here")
        await mailer.send_sign_in_code("admin@example.com", "654321")

    assert "SMTP unconfigured" in caplog.text
    assert "Scrape failed" in caplog.text
    assert "654321" in caplog.text


async def test_raising_sender_in_send_alert_is_caught_and_logged(make_settings, caplog):
    """A broken mail relay must not propagate out of send_alert."""

    def bad_sender(from_addr, to, subject, text):
        raise ConnectionError("relay down")

    mailer = create_mailer(make_settings(smtp_host="smtp-relay.brevo.com"), sender=bad_sender)

    with caplog.at_level(logging.ERROR, logger="app.mailer"):
        await mailer.send_alert("admin@example.com", "Scrape failed", "details here")  # must not raise

    assert "alert email to" in caplog.text
    assert "relay down" in caplog.text