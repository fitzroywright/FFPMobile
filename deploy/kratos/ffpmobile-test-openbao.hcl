path "secret/data/aegis/ffpmobile-test/ffpmobile-inventory-readonly" {
  capabilities = ["read"]
}
# Grant the separate count-processor policy only after database review.
path "secret/data/aegis/ffpmobile-test/ffpmobile-xaf-service-token" {
  capabilities = ["read"]
}
