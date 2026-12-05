export function passwordRequirements(password: string) {
  return [
    { label: "12 to 256 characters", met: password.length >= 12 && password.length <= 256 },
    { label: "At least one uppercase letter", met: /\p{Lu}/u.test(password) },
    { label: "At least one number", met: /\p{Nd}/u.test(password) },
    { label: "At least one symbol, such as !, @, or #", met: /[\p{P}\p{S}]/u.test(password) },
  ];
}
