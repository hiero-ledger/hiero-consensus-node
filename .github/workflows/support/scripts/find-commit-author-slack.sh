#!/usr/bin/env bash
# Looks up the Slack user whose profile email matches EMAIL and sets SLACK_USER_ID
# to a mention of them, or to a "no match" message.
#
# Source this script rather than running it with `bash`: a child process cannot
# set SLACK_USER_ID in the caller, and cannot read an EMAIL the caller did not export.
set -eo pipefail

echo "Running script to find commit author in Slack with email '${EMAIL}'."

: "${EMAIL:?EMAIL environment variable must be set}"
: "${SLACK_BOT_TOKEN:?SLACK_BOT_TOKEN environment variable must be set}"

SLACK_USER_ID=$(curl -s -X GET "https://slack.com/api/users.list" \
  -H "Authorization: Bearer ${SLACK_BOT_TOKEN}" | jq -r --arg email "${EMAIL}" \
  '.members[] | select((.profile.email // "" | ascii_downcase) == ($email | ascii_downcase)) | .name')

if [[ -z "${SLACK_USER_ID}" || "${SLACK_USER_ID}" == "null" ]]; then
  echo "No Slack user found for email: ${EMAIL}"
  SLACK_USER_ID="No matching slack user found"
else
  echo "Found slack user for email: ${EMAIL}"
  SLACK_USER_ID="<@${SLACK_USER_ID}>"
fi
echo "Found the Slack user ${SLACK_USER_ID}"
