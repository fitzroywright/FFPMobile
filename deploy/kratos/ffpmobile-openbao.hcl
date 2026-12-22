path "secret/data/aegis/ffpmobile/ffpmobile-inventory-readonly" {
  capabilities = ["read"]
}
# Grant the separate count-processor policy only after database review.
path "secret/data/aegis/ffpmobile/ffpmobile-xaf-service-token" {
  capabilities = ["read"]
}
