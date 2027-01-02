// Switch provider-specific model fields and edit Skills and tool Limits.
const form = document.getElementById("agent")
const cli = form.elements.cli
cli.addEventListener("change", () => form.querySelectorAll("fieldset[data-cli]").forEach(set => set.disabled = set.dataset.cli !== cli.value))

const addSkill = document.getElementById("add-skill")
addSkill?.addEventListener("change", () => {
    const name = addSkill.value.trim()
    if (![...document.querySelectorAll("#skill-list option")].some(option => option.value === name)) return
    if (![...addSkill.parentElement.querySelectorAll(".c input")].some(input => input.value === name)) {
        const chip = document.getElementById("skill-chip").content.firstElementChild.cloneNode(true)
        chip.querySelector("input").value = name
        chip.querySelector("svg").after(name)
        addSkill.before(chip)
    }
    addSkill.value = ""
})

function addRule(limits) {
    const row = Object.assign(document.createElement("div"), {className: "row"})
    row.innerHTML = '<label class="cap grow">Rule<input class="mono"></label><button type="button" class="ghost" title="Remove">×</button>'
    const rule = row.querySelector("input")
    Object.assign(rule, {name: `limit.${limits.dataset.tool}`, placeholder: `e.g. ${limits.dataset.example}`})
    limits.querySelector("[data-add]").before(row)
    rule.focus()
}

for (const tools of [form, document.getElementById("your-skills")].filter(Boolean)) {
    tools.addEventListener("click", event => {
        const button = event.target.closest("button[type=button]")
        if (!button) return
        if (button.title === "Remove") button.parentElement.remove() // a Skill's chip, or a Limit… rule
        else if (button.hasAttribute("data-limit")) {
            const limits = button.parentElement.querySelector(".tlim")
            limits.hidden = false
            button.replaceWith(document.createElement("span"))
            addRule(limits)
        } else if (button.hasAttribute("data-add")) addRule(button.parentElement)
    })
}
